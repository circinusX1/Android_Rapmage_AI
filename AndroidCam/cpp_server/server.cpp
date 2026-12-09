// Compile: g++ -std=c++17 -O2 -pthread server.cpp -o ghitara_cam_server
#include <arpa/inet.h>
#include <netinet/in.h>
#include <sys/socket.h>
#include <unistd.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstring>
#include <ctime>
#include <iomanip>
#include <iostream>
#include <map>
#include <memory>
#include <mutex>
#include <set>
#include <sstream>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>

std::string WEB_USER = "marius";
std::string WEB_PASSWORD = "chincisan";

const std::string SERVER_SECRET_TOKEN = "marius";
const int CAMERA_TCP_PORT = 9900;
const int CAMERA_UDP_PORT = 9901;
const int BROWSER_HTTP_PORT = 8980;

std::set<std::string> g_allowed_camera_ips;

bool valid_ipv4(const std::string& ip) {
    sockaddr_in addr{};
    return inet_pton(AF_INET, ip.c_str(), &addr.sin_addr) == 1;
}

std::string ipv4_from_sockaddr(const sockaddr_in& addr) {
    char buffer[INET_ADDRSTRLEN] = {0};
    inet_ntop(AF_INET, &addr.sin_addr, buffer, sizeof(buffer));
    return buffer;
}

bool is_allowed_camera_ip(const std::string& ip) {
    return g_allowed_camera_ips.find(ip) != g_allowed_camera_ips.end();
}

struct ProxyStream {
    int browser_fd;
    std::atomic<bool> active{true};
};

struct CameraSession {
    std::string id;
    std::string name;
    int cam_fd;
    std::mutex write_mtx;
    std::mutex streams_mtx;
    std::map<uint32_t, std::shared_ptr<ProxyStream>> streams;
    uint32_t next_stream_id = 1;
    std::vector<uint8_t> latest_udp_jpeg;
    std::mutex udp_mtx;
};

std::mutex g_cams_mtx;
std::map<std::string, std::shared_ptr<CameraSession>> g_cameras;
std::mutex g_log_mtx;
std::mutex g_sessions_mtx;
std::unordered_map<std::string, bool> g_web_sessions;
std::atomic<uint64_t> g_session_counter{1};

char hex_to_char(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'f') return c - 'a' + 10;
    if (c >= 'A' && c <= 'F') return c - 'A' + 10;
    return 0;
}

std::string url_decode(const std::string& value) {
    std::string decoded;
    decoded.reserve(value.size());
    for (size_t i = 0; i < value.size(); ++i) {
        if (value[i] == '+') decoded.push_back(' ');
        else if (value[i] == '%' && i + 2 < value.size()) {
            decoded.push_back(static_cast<char>((hex_to_char(value[i + 1]) << 4) | hex_to_char(value[i + 2])));
            i += 2;
        } else decoded.push_back(value[i]);
    }
    return decoded;
}

std::string get_header_value(const std::string& request, const std::string& header_name) {
    std::istringstream lines(request);
    std::string line;
    while (std::getline(lines, line)) {
        if (!line.empty() && line.back() == '\r') line.pop_back();
        size_t colon = line.find(':');
        if (colon != std::string::npos) {
            std::string name = line.substr(0, colon);
            if (name == header_name) {
                size_t start = line.substr(colon + 1).find_first_not_of(" \t");
                return start == std::string::npos ? "" : line.substr(colon + 1 + start);
            }
        }
    }
    return "";
}

bool is_web_authenticated(const std::string& request) {
    std::string cookie = get_header_value(request, "Cookie");
    const std::string prefix = "TelefonCamSession=";
    size_t pos = cookie.find(prefix);
    if (pos == std::string::npos) return false;
    std::string token = cookie.substr(pos + prefix.size());
    size_t end = token.find(';');
    if (end != std::string::npos) token.resize(end);
    std::lock_guard<std::mutex> lk(g_sessions_mtx);
    return g_web_sessions.find(token) != g_web_sessions.end();
}

std::string get_request_body(const std::string& request) {
    size_t pos = request.find("\r\n\r\n");
    return pos == std::string::npos ? "" : request.substr(pos + 4);
}

std::string timestamp_now() {
    const auto now = std::chrono::system_clock::now();
    const std::time_t time = std::chrono::system_clock::to_time_t(now);
    std::tm tm{};
    localtime_r(&time, &tm);
    std::ostringstream out;
    out << std::put_time(&tm, "%Y-%m-%d %H:%M:%S");
    return out.str();
}

void log_activity(const std::string& message) {
    std::lock_guard<std::mutex> lk(g_log_mtx);
    std::cout << "[" << timestamp_now() << "] " << message << std::endl;
}

bool send_all(int fd, const void* buf, size_t len) {
    const char* ptr = static_cast<const char*>(buf);
    while (len > 0) {
        ssize_t sent = send(fd, ptr, len, MSG_NOSIGNAL);
        if (sent <= 0) return false;
        ptr += sent;
        len -= sent;
    }
    return true;
}

bool recv_all(int fd, void* buf, size_t len) {
    char* ptr = static_cast<char*>(buf);
    while (len > 0) {
        ssize_t recvd = recv(fd, ptr, len, 0);
        if (recvd <= 0) return false;
        ptr += recvd;
        len -= recvd;
    }
    return true;
}

void udp_receiver_loop() {
    int udp_fd = socket(AF_INET, SOCK_DGRAM, 0);
    if (udp_fd < 0) return;

    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = INADDR_ANY;
    addr.sin_port = htons(CAMERA_UDP_PORT);
    if (bind(udp_fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) < 0) {
        close(udp_fd);
        return;
    }

    std::vector<uint8_t> buf(65535);
    while (true) {
        sockaddr_in sender{};
        socklen_t sender_len = sizeof(sender);
        ssize_t n = recvfrom(udp_fd, buf.data(), buf.size(), 0,
                             reinterpret_cast<sockaddr*>(&sender), &sender_len);
        if (n <= 0) continue;

        std::string sender_ip = ipv4_from_sockaddr(sender);
        if (!is_allowed_camera_ip(sender_ip)) {
            log_activity("UDP camera packet rejected from unallowed IP: " + sender_ip);
            continue;
        }

        auto first_sep = std::find(buf.begin(), buf.begin() + n, '|');
        if (first_sep == buf.begin() + n) continue;
        std::string token(buf.begin(), first_sep);
        if (token != SERVER_SECRET_TOKEN) continue;

        auto second_sep = std::find(first_sep + 1, buf.begin() + n, '|');
        if (second_sep == buf.begin() + n) continue;
        std::string cam_id(first_sep + 1, second_sep);

        std::shared_ptr<CameraSession> cam;
        {
            std::lock_guard<std::mutex> lk(g_cams_mtx);
            auto it = g_cameras.find(cam_id);
            if (it != g_cameras.end()) cam = it->second;
        }
        if (cam) {
            std::lock_guard<std::mutex> lk(cam->udp_mtx);
            cam->latest_udp_jpeg.assign(second_sep + 1, buf.begin() + n);
        }
    }
}

void handle_camera_connection(int cam_fd) {
    char line[512] = {0};
    ssize_t n = recv(cam_fd, line, sizeof(line) - 1, 0);
    if (n <= 0) { close(cam_fd); return; }

    std::istringstream iss(line);
    std::string cmd, token, cam_id, cam_name;
    iss >> cmd >> token >> cam_id;
    std::getline(iss, cam_name);
    if (!cam_name.empty() && cam_name[0] == ' ') cam_name.erase(0, 1);

    if (cmd != "AUTH" || token != SERVER_SECRET_TOKEN) {
        log_activity("AUTH rejected from camera connection");
        send_all(cam_fd, "ERR_AUTH\n", 9);
        close(cam_fd);
        return;
    }

    send_all(cam_fd, "OK\n", 3);
    if (cam_id == "TEST") {
        close(cam_fd);
        return;
    }

    auto session = std::make_shared<CameraSession>();
    session->id = cam_id;
    session->name = cam_name.empty() ? cam_id : cam_name;
    session->cam_fd = cam_fd;

    {
        std::lock_guard<std::mutex> lk(g_cams_mtx);
        g_cameras[cam_id] = session;
    }
    log_activity("[+] Camera registered: " + session->name + " (" + cam_id + ")");

    while (true) {
        uint32_t header[2];
        if (!recv_all(cam_fd, header, sizeof(header))) break;
        uint32_t stream_id = ntohl(header[0]);
        uint32_t payload_len = ntohl(header[1]);

        std::vector<char> payload(payload_len);
        if (payload_len > 0 && !recv_all(cam_fd, payload.data(), payload_len)) break;

        std::shared_ptr<ProxyStream> ps;
        {
            std::lock_guard<std::mutex> lk(session->streams_mtx);
            auto it = session->streams.find(stream_id);
            if (it != session->streams.end()) ps = it->second;
        }

        if (ps && ps->active) {
            if (payload_len == 0) {
                shutdown(ps->browser_fd, SHUT_WR);
                ps->active = false;
            } else if (!send_all(ps->browser_fd, payload.data(), payload_len)) {
                ps->active = false;
            }
        }
    }

    {
        std::lock_guard<std::mutex> lk(g_cams_mtx);
        g_cameras.erase(cam_id);
    }
    close(cam_fd);
    log_activity("Camera disconnected: " + cam_id);
}

void handle_browser_request(int browser_fd) {
    char buf[4096] = {0};
    ssize_t n = recv(browser_fd, buf, sizeof(buf) - 1, 0);
    if (n <= 0) { close(browser_fd); return; }

    std::string req(buf, n);
    std::istringstream iss(req);
    std::string method, path, proto;
    iss >> method >> path >> proto;

    log_activity("Browser request: " + method + " " + path);

    if (path == "/" || path == "/index.html") {
        if (!is_web_authenticated(req)) {
            std::ostringstream html;
            html << "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>"
                 << "<title>TeleFonCam Login</title><style>body{font-family:system-ui,sans-serif;background:#0f172a;color:#f8fafc;display:grid;place-items:center;min-height:100vh;margin:0}"
                 << ".login{background:#1e293b;padding:2rem;border-radius:12px;width:min(360px,calc(100% - 3rem));box-shadow:0 10px 30px #0008}"
                 << "input,button{box-sizing:border-box;width:100%;padding:.75rem;margin:.5rem 0;border-radius:6px;border:0;font-size:1rem}"
                 << "button{background:#38bdf8;color:#0f172a;font-weight:bold;cursor:pointer}</style></head><body>"
                 << "<form class='login' method='POST' action='/login'><h2>TeleFonCam</h2>"
                 << "<input type='text' name='username' placeholder='User' autocomplete='username' required>"
                 << "<input type='password' name='password' placeholder='Password' autocomplete='current-password' required>"
                 << "<button type='submit'>Sign in</button></form></body></html>";
            std::string body = html.str();
            std::string resp = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: " +
                               std::to_string(body.size()) + "\r\nConnection: close\r\n\r\n" + body;
            send_all(browser_fd, resp.data(), resp.size());
            close(browser_fd);
            return;
        }

        std::ostringstream html;
        html << "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>"
             << "<title>TeleFonCam Cameras</title><style>body{font-family:system-ui,sans-serif;background:#0f172a;color:#f8fafc;padding:2rem;}"
             << ".card{background:#1e293b;padding:1.2rem;margin:1rem 0;border-radius:8px;}"
             << "a{color:#38bdf8;font-size:1.2rem;font-weight:bold;text-decoration:none;}</style></head><body>"
             << "<h1>Available Cameras</h1>";
        {
            std::lock_guard<std::mutex> lk(g_cams_mtx);
            if (g_cameras.empty()) {
                html << "<p>No cameras currently online.</p>";
            } else {
                for (const auto& [id, cam] : g_cameras) {
                    html << "<div class='card'><a href='/cam/" << id << "/'>"
                         << cam->name << " (ID: " << id << ")</a></div>";
                }
            }
        }
        html << "</body></html>";
        std::string body = html.str();
        std::string resp = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: " +
                           std::to_string(body.size()) + "\r\nConnection: close\r\n\r\n" + body;
        send_all(browser_fd, resp.data(), resp.size());
        close(browser_fd);
        return;
    }

    if (path == "/login" && method == "POST") {
        std::string username;
        std::string password;
        std::string body = get_request_body(req);
        std::istringstream fields(body);
        std::string field;
        while (std::getline(fields, field, '&')) {
            size_t eq = field.find('=');
            if (eq == std::string::npos) continue;
            std::string key = url_decode(field.substr(0, eq));
            std::string value = url_decode(field.substr(eq + 1));
            if (key == "username") username = value;
            if (key == "password") password = value;
        }

        if (username == WEB_USER && password == WEB_PASSWORD) {
            std::string session_token = std::to_string(g_session_counter++);
            {
                std::lock_guard<std::mutex> lk(g_sessions_mtx);
                g_web_sessions[session_token] = true;
            }
            log_activity("Successful web login for user: " + username);
            std::string resp = "HTTP/1.1 302 Found\r\nLocation: /index.html\r\nSet-Cookie: TelefonCamSession=" +
                               session_token + "; HttpOnly; Path=/\r\nContent-Length: 0\r\n\r\n";
            send_all(browser_fd, resp.data(), resp.size());
        } else {
            log_activity("Failed web login attempt for user: " + (username.empty() ? "<empty>" : username));
            std::this_thread::sleep_for(std::chrono::seconds(5));
            std::ostringstream html;
            html << "<!DOCTYPE html><html><head><meta name='viewport' content='width=device-width,initial-scale=1'>"
                 << "<title>TeleFonCam Login</title><style>body{font-family:system-ui,sans-serif;background:#0f172a;color:#f8fafc;display:grid;place-items:center;min-height:100vh;margin:0}"
                 << ".login{background:#1e293b;padding:2rem;border-radius:12px;width:min(360px,calc(100% - 3rem));box-shadow:0 10px 30px #0008}"
                 << "input,button{box-sizing:border-box;width:100%;padding:.75rem;margin:.5rem 0;border-radius:6px;border:0;font-size:1rem}"
                 << "button{background:#38bdf8;color:#0f172a;font-weight:bold;cursor:pointer}</style></head><body>"
                 << "<form class='login' method='POST' action='/login'><h2>TeleFonCam</h2>"
                 << "<input type='text' name='username' placeholder='User' autocomplete='username' required>"
                 << "<input type='password' name='password' placeholder='Password' autocomplete='current-password' required>"
                 << "<button type='submit'>Sign in</button></form></body></html>";
            std::string page = html.str();
            std::string resp = "HTTP/1.1 200 OK\r\nContent-Type: text/html\r\nContent-Length: " +
                               std::to_string(page.size()) + "\r\nConnection: close\r\n\r\n" + page;
            send_all(browser_fd, resp.data(), resp.size());
        }
        close(browser_fd);
        return;
    }

    if (path.rfind("/cam/", 0) == 0) {
        if (!is_web_authenticated(req)) {
            std::string resp = "HTTP/1.1 302 Found\r\nLocation: /index.html\r\nContent-Length: 0\r\n\r\n";
            send_all(browser_fd, resp.data(), resp.size());
            close(browser_fd);
            return;
        }
        size_t id_start = 5;
        size_t slash_pos = path.find('/', id_start);
        if (slash_pos == std::string::npos) {
            std::string loc = path + "/";
            std::string resp = "HTTP/1.1 301 Moved Permanently\r\nLocation: " + loc + "\r\nContent-Length: 0\r\n\r\n";
            send_all(browser_fd, resp.data(), resp.size());
            close(browser_fd);
            return;
        }

        std::string cam_id = path.substr(id_start, slash_pos - id_start);
        std::string sub_path = path.substr(slash_pos);

        log_activity("Camera route: " + cam_id + " -> " + method + " " + sub_path);
        if (sub_path.find("/api/") != std::string::npos) {
            log_activity("User command for camera " + cam_id + ": " + sub_path);
        }

        std::shared_ptr<CameraSession> cam;
        {
            std::lock_guard<std::mutex> lk(g_cams_mtx);
            auto it = g_cameras.find(cam_id);
            if (it != g_cameras.end()) cam = it->second;
        }

        if (!cam) {
            std::string resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 14\r\n\r\nCamera offline";
            send_all(browser_fd, resp.data(), resp.size());
            close(browser_fd);
            return;
        }

        size_t path_pos = req.find(path);
        if (path_pos != std::string::npos) {
            req.replace(path_pos, path.size(), sub_path);
        }

        const std::string cookie_header = "Cookie: TeleFonCamSession=" + SERVER_SECRET_TOKEN + "\r\n";
        size_t line_end = req.find("\r\n");
        if (line_end != std::string::npos) {
            req.insert(line_end + 2, cookie_header);
        }

        uint32_t stream_id;
        auto ps = std::make_shared<ProxyStream>();
        ps->browser_fd = browser_fd;
        {
            std::lock_guard<std::mutex> lk(cam->streams_mtx);
            stream_id = cam->next_stream_id++;
            cam->streams[stream_id] = ps;
        }

        uint32_t header[2] = {htonl(stream_id), htonl(static_cast<uint32_t>(req.size()))};
        {
            std::lock_guard<std::mutex> lk(cam->write_mtx);
            send_all(cam->cam_fd, header, sizeof(header));
            send_all(cam->cam_fd, req.data(), req.size());
        }

        char discard[256];
        while (ps->active && recv(browser_fd, discard, sizeof(discard), 0) > 0) {}
        ps->active = false;

        {
            std::lock_guard<std::mutex> lk(cam->streams_mtx);
            cam->streams.erase(stream_id);
        }
        close(browser_fd);
        return;
    }

    std::string resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 9\r\n\r\nNot Found";
    send_all(browser_fd, resp.data(), resp.size());
    close(browser_fd);
}

int create_tcp_listener(int port) {
    int fd = socket(AF_INET, SOCK_STREAM, 0);
    int opt = 1;
    setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt));
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = INADDR_ANY;
    addr.sin_port = htons(port);
    bind(fd, reinterpret_cast<sockaddr*>(&addr), sizeof(addr));
    listen(fd, 64);
    return fd;
}

std::string current_time() {
    auto now = std::chrono::system_clock::now();
    auto now_c = std::chrono::system_clock::to_time_t(now);
    std::ostringstream oss;
    oss << std::put_time(std::localtime(&now_c), "%Y-%m-%d %H:%M:%S");
    return oss.str();
}

bool is_ip_allowed(const std::string& ip) {
    return g_allowed_camera_ips.find(ip) != g_allowed_camera_ips.end();
}

void add_allowed_ip(const std::string& ip) {
    g_allowed_camera_ips.insert(ip);
}

void remove_allowed_ip(const std::string& ip) {
    g_allowed_camera_ips.erase(ip);
}

int main(int argc, char* argv[]) {
    for (int i = 1; i < argc; ++i) {
        std::string arg(argv[i]);
        if (arg.rfind("user=", 0) == 0) WEB_USER = arg.substr(5);
        else if (arg.rfind("password=", 0) == 0) WEB_PASSWORD = arg.substr(9);
        else if (arg.rfind("allow=", 0) == 0) {
            std::string ip = arg.substr(6);
            if (!valid_ipv4(ip)) {
                std::cerr << "Invalid allow IP: " << ip << "\n";
                return 1;
            }
            g_allowed_camera_ips.insert(ip);
        } else if (arg == "--user" && i + 1 < argc) WEB_USER = argv[++i];
        else if (arg == "--password" && i + 1 < argc) WEB_PASSWORD = argv[++i];
        else if (arg == "--allow" && i + 1 < argc) {
            std::string ip = argv[++i];
            if (!valid_ipv4(ip)) {
                std::cerr << "Invalid allow IP: " << ip << "\n";
                return 1;
            }
            g_allowed_camera_ips.insert(ip);
        }
    }

    if (g_allowed_camera_ips.empty()) {
        std::cerr << "Mandatory argument missing: allow=IP (repeat allow=IP for multiple camera IPs)\n";
        return 1;
    }

    int cam_listen_fd = create_tcp_listener(CAMERA_TCP_PORT);
    int web_listen_fd = create_tcp_listener(BROWSER_HTTP_PORT);

    std::cout << "Ghitara Relay Server running:\n"
              << " - Camera Registration TCP Port: " << CAMERA_TCP_PORT << "\n"
              << " - Camera UDP Telemetry Port:    " << CAMERA_UDP_PORT << "\n"
              << " - Browser Web Interface Port:   " << BROWSER_HTTP_PORT << "\n";

    std::thread(udp_receiver_loop).detach();

    std::thread([&]() {
        while (true) {
            sockaddr_in sender{};
            socklen_t sender_len = sizeof(sender);
            int cfd = accept(cam_listen_fd, reinterpret_cast<sockaddr*>(&sender), &sender_len);
            if (cfd >= 0) {
                std::string sender_ip = ipv4_from_sockaddr(sender);
                if (!is_allowed_camera_ip(sender_ip)) {
                    log_activity("TCP camera connection rejected from unallowed IP: " + sender_ip);
                    close(cfd);
                    continue;
                }
                std::thread(handle_camera_connection, cfd).detach();
            }
        }
    }).detach();

    while (true) {
        int bfd = accept(web_listen_fd, nullptr, nullptr);
        if (bfd >= 0) std::thread(handle_browser_request, bfd).detach();
    }
    return 0;
}

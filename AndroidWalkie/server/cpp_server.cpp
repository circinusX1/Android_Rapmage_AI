#include <arpa/inet.h>
#include <netinet/in.h>
#include <signal.h>
#include <sys/socket.h>
#include <unistd.h>
#include <nlohmann/json.hpp>
#include <openssl/evp.h>
#include <openssl/sha.h>
#include <openssl/rand.h>
#include <algorithm>
#include <atomic>
#include <cctype>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <filesystem>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <mutex>
#include <sstream>
#include <string>
#include <thread>
#include <unordered_map>
#include <vector>
#include <queue>
#include <condition_variable>

namespace fs = std::filesystem;
using json = nlohmann::json;

struct PeerInfo {
    int tcp_fd = -1;
    std::string tcp_ip;
    uint16_t tcp_port = 0;
    std::string public_udp_ip;
    uint16_t public_udp_port = 0;
    std::string local_ip;
    std::string local_netmask;
    uint16_t local_udp_port = 0;
    bool online = false;
    std::chrono::steady_clock::time_point last_ping;
    std::mutex write_mtx;
};

static std::atomic<bool> g_running{true};
static int g_tcp_listen_fd = -1;
static int g_udp_fd = -1;

static void handle_signal(int sig) {
    (void)sig;
    g_running.store(false);
    if (g_tcp_listen_fd >= 0) {
        shutdown(g_tcp_listen_fd, SHUT_RDWR);
        close(g_tcp_listen_fd);
        g_tcp_listen_fd = -1;
    }
    if (g_udp_fd >= 0) {
        close(g_udp_fd);
        g_udp_fd = -1;
    }
}

static void install_signal_handlers() {
    struct sigaction sa{};
    sa.sa_handler = handle_signal;
    sigemptyset(&sa.sa_mask);
    sa.sa_flags = 0;
    sigaction(SIGINT, &sa, nullptr);
    sigaction(SIGTERM, &sa, nullptr);
}

static bool set_reuse(int fd) {
    int opt = 1;
    if (setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &opt, sizeof(opt)) < 0) return false;
#ifdef SO_REUSEPORT
    if (setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &opt, sizeof(opt)) < 0) return false;
#endif
    return true;
}

static std::string timestamp() {
    auto now = std::chrono::system_clock::now();
    std::time_t t = std::chrono::system_clock::to_time_t(now);
    std::tm tm_buf{};
    localtime_r(&t, &tm_buf);
    std::ostringstream oss;
    oss << std::put_time(&tm_buf, "%Y-%m-%d %H:%M:%S");
    return oss.str();
}

static void log_event(const std::string& msg) {
    std::cout << "[" << timestamp() << "] " << msg << std::endl;
}

static std::string sanitize_name(const std::string& raw) {
    std::string out;
    for (unsigned char c : raw) {
        if (std::isalnum(c) || c == '_' || c == '-') {
            out.push_back(static_cast<char>(c));
        }
    }
    return out;
}

// Crypto helpers matching Android CryptoHelper (AES-256-GCM, key=SHA256(password))
static std::vector<unsigned char> derive_key(const std::string& password) {
    std::vector<unsigned char> key(32);
    SHA256(reinterpret_cast<const unsigned char*>(password.data()), password.size(), key.data());
    return key;
}

static std::string base64_encode(const std::vector<unsigned char>& data) {
    static const char* tbl = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
    std::string out;
    int val = 0, valb = -6;
    for (unsigned char c : data) {
        val = (val << 8) + c;
        valb += 8;
        while (valb >= 0) {
            out.push_back(tbl[(val >> valb) & 0x3F]);
            valb -= 6;
        }
    }
    if (valb > -6) out.push_back(tbl[((val << 8) >> (valb + 8)) & 0x3F]);
    while (out.size() % 4) out.push_back('=');
    return out;
}

static std::vector<unsigned char> base64_decode(const std::string& in) {
    static const int T[256] = {
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,
        -1,-1,-1,-1,-1,-1,-1,-1,-1,-1,-1,62,-1,-1,-1,63,
        52,53,54,55,56,57,58,59,60,61,-1,-1,-1,-1,-1,-1,
        -1, 0, 1, 2, 3, 4, 5, 6, 7, 8, 9,10,11,12,13,14,
        15,16,17,18,19,20,21,22,23,24,25,-1,-1,-1,-1,-1,
        -1,26,27,28,29,30,31,32,33,34,35,36,37,38,39,40,
        41,42,43,44,45,46,47,48,49,50,51,-1,-1,-1,-1,-1
    };
    std::vector<unsigned char> out;
    int val = 0, valb = -8;
    for (unsigned char c : in) {
        if (T[c] == -1) break;
        val = (val << 6) + T[c];
        valb += 6;
        if (valb >= 0) {
            out.push_back(static_cast<unsigned char>((val >> valb) & 0xFF));
            valb -= 8;
        }
    }
    return out;
}

static std::vector<unsigned char> aes_gcm_encrypt(const std::vector<unsigned char>& key, const std::string& plain) {
    std::vector<unsigned char> iv(12);
    RAND_bytes(iv.data(), 12);

    EVP_CIPHER_CTX* ctx = EVP_CIPHER_CTX_new();
    EVP_EncryptInit_ex(ctx, EVP_aes_256_gcm(), nullptr, nullptr, nullptr);
    EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_GCM_SET_IVLEN, 12, nullptr);
    EVP_EncryptInit_ex(ctx, nullptr, nullptr, key.data(), iv.data());

    std::vector<unsigned char> cipher(plain.size() + 16);
    int len = 0, total = 0;
    EVP_EncryptUpdate(ctx, cipher.data(), &len, reinterpret_cast<const unsigned char*>(plain.data()), static_cast<int>(plain.size()));
    total = len;
    EVP_EncryptFinal_ex(ctx, cipher.data() + len, &len);
    total += len;

    unsigned char tag[16];
    EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_GCM_GET_TAG, 16, tag);
    EVP_CIPHER_CTX_free(ctx);

    std::vector<unsigned char> result;
    result.insert(result.end(), iv.begin(), iv.end());
    result.insert(result.end(), cipher.begin(), cipher.begin() + total);
    result.insert(result.end(), tag, tag + 16);
    return result;
}

static std::string aes_gcm_decrypt(const std::vector<unsigned char>& key, const std::vector<unsigned char>& payload) {
    if (payload.size() < 12 + 16) return "";
    const unsigned char* iv = payload.data();
    const unsigned char* tag = payload.data() + payload.size() - 16;
    const unsigned char* cipher = payload.data() + 12;
    int cipher_len = static_cast<int>(payload.size() - 12 - 16);

    EVP_CIPHER_CTX* ctx = EVP_CIPHER_CTX_new();
    EVP_DecryptInit_ex(ctx, EVP_aes_256_gcm(), nullptr, nullptr, nullptr);
    EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_GCM_SET_IVLEN, 12, nullptr);
    EVP_DecryptInit_ex(ctx, nullptr, nullptr, key.data(), iv);
    EVP_CIPHER_CTX_ctrl(ctx, EVP_CTRL_GCM_SET_TAG, 16, const_cast<unsigned char*>(tag));

    std::vector<unsigned char> plain(cipher_len);
    int len = 0;
    if (EVP_DecryptUpdate(ctx, plain.data(), &len, cipher, cipher_len) != 1) {
        EVP_CIPHER_CTX_free(ctx);
        return "";
    }
    int total = len;
    if (EVP_DecryptFinal_ex(ctx, plain.data() + len, &len) != 1) {
        EVP_CIPHER_CTX_free(ctx);
        return "";
    }
    total += len;
    EVP_CIPHER_CTX_free(ctx);
    return std::string(reinterpret_cast<char*>(plain.data()), total);
}

class TcpPeerPairingServer {
    int listen_fd_ = -1;
    int udp_fd_ = -1;
    std::string password_;
    std::vector<unsigned char> key_;
    const std::string users_dir_ = "users";
    std::mutex mtx_;
    std::unordered_map<std::string, std::shared_ptr<PeerInfo>> peers_;

public:
    TcpPeerPairingServer(unsigned short tcp_port, std::string password)
        : password_(std::move(password)), key_(derive_key(password_)) {
        if (!fs::exists(users_dir_)) {
            fs::create_directories(users_dir_);
        }
        load_persisted_users();

        // TCP
        listen_fd_ = socket(AF_INET, SOCK_STREAM, 0);
        if (listen_fd_ < 0) throw std::runtime_error("Failed to create TCP listen socket");
        g_tcp_listen_fd = listen_fd_;

        sockaddr_in addr{};
        addr.sin_family = AF_INET;
        addr.sin_addr.s_addr = INADDR_ANY;
        addr.sin_port = htons(tcp_port);

        if (!set_reuse(listen_fd_) || bind(listen_fd_, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) < 0) {
            std::string cmd = "fuser -k " + std::to_string(tcp_port) + "/tcp >/dev/null 2>&1";
            std::system(cmd.c_str());
            usleep(200000);
            set_reuse(listen_fd_);
            if (bind(listen_fd_, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) < 0)
                throw std::runtime_error("Failed to bind TCP port " + std::to_string(tcp_port));
        }
        if (listen(listen_fd_, 128) < 0)
            throw std::runtime_error("Failed to listen on TCP");

        // UDP on same port
        udp_fd_ = socket(AF_INET, SOCK_DGRAM, 0);
        if (udp_fd_ < 0) throw std::runtime_error("Failed to create UDP socket");
        g_udp_fd = udp_fd_;
        set_reuse(udp_fd_);
        if (bind(udp_fd_, reinterpret_cast<sockaddr*>(&addr), sizeof(addr)) < 0)
            throw std::runtime_error("Failed to bind UDP port " + std::to_string(tcp_port));

        log_event("TCP+UDP Peer-Pairing Relay listening on port " + std::to_string(tcp_port));
    }

    ~TcpPeerPairingServer() {
        if (listen_fd_ >= 0) close(listen_fd_);
        if (udp_fd_ >= 0) close(udp_fd_);
    }

    void run() {
        std::thread udp_thread(&TcpPeerPairingServer::udp_loop, this);
        udp_thread.detach();

        while (g_running.load()) {
            sockaddr_in client_addr{};
            socklen_t len = sizeof(client_addr);
            int client_fd = accept(listen_fd_, reinterpret_cast<sockaddr*>(&client_addr), &len);
            if (client_fd < 0) {
                if (!g_running.load()) break;
                continue;
            }

            char ip_buf[INET_ADDRSTRLEN] = {0};
            inet_ntop(AF_INET, &client_addr.sin_addr, ip_buf, sizeof(ip_buf));
            std::string ip_str(ip_buf);
            uint16_t port_num = ntohs(client_addr.sin_port);

            log_event("TCP ACCESS from " + ip_str + ":" + std::to_string(port_num));
            std::thread(&TcpPeerPairingServer::handle_client, this, client_fd, ip_str, port_num).detach();
        }
        log_event("TCP server stopped cleanly.");
    }

private:
    void load_persisted_users() {
        std::error_code ec;
        fs::create_directories(users_dir_, ec);
        if (ec) {
            throw std::runtime_error("Cannot create users directory: " + ec.message());
        }

        for (const auto& entry : fs::directory_iterator(users_dir_)) {
            if (!entry.is_regular_file() || entry.path().extension() != ".json")
                continue;

            const std::string filename_user = sanitize_name(entry.path().stem().string());
            if (filename_user.empty() || filename_user != entry.path().stem().string())
                continue;

            try {
                std::ifstream in(entry.path());
                if (!in)
                    continue;

                json record;
                in >> record;

                const std::string stored_name = sanitize_name(record.value("name", filename_user));
                if (stored_name.empty() || stored_name != filename_user)
                    continue;

                auto info = std::make_shared<PeerInfo>();
                // Restore the saved registration details, but always start offline.
                info->local_ip = record.value("local_ip", std::string{});
                info->local_netmask = record.value("local_netmask", std::string{});
                info->local_udp_port = record.value("local_udp_port", static_cast<uint16_t>(0));
                info->online = false;
                info->tcp_fd = -1;
                peers_[stored_name] = info;
                log_event("Loaded registered user '" + stored_name + "'");
            } catch (const std::exception& e) {
                log_event("Skipping invalid user file '" + entry.path().string() +
                          "': " + e.what());
            }
        }
    }

    bool save_persisted_user(const std::string& name,
                             const std::string& local_ip,
                             const std::string& local_netmask,
                             uint16_t local_udp_port) {
        const std::string safe_name = sanitize_name(name);
        if (safe_name.empty() || safe_name != name)
            return false;

        const fs::path user_file = fs::path(users_dir_) / (safe_name + ".json");
        const fs::path temp_file = user_file.string() + ".tmp";

        json record = {
            {"name", safe_name},
            {"local_ip", local_ip},
            {"local_netmask", local_netmask},
            {"local_udp_port", local_udp_port},
            {"updated_at", timestamp()}
        };

        try {
            {
                std::ofstream out(temp_file, std::ios::trunc);
                if (!out)
                    throw std::runtime_error("cannot open temporary user file");
                out << record.dump(2) << "\\n";
                out.flush();
                if (!out)
                    throw std::runtime_error("cannot write user file");
            }

            // Rename keeps readers from seeing a partially written JSON file.
            std::error_code ec;
            fs::rename(temp_file, user_file, ec);
            if (ec) {
                // Some filesystems do not replace an existing destination.
                fs::remove(user_file, ec);
                ec.clear();
                fs::rename(temp_file, user_file, ec);
            }
            if (ec)
                throw std::runtime_error("rename failed: " + ec.message());

            return true;
        } catch (const std::exception& e) {
            std::error_code ignored;
            fs::remove(temp_file, ignored);
            log_event("Failed to save user '" + safe_name + "': " + e.what());
            return false;
        }
    }

    void send_encrypted(const std::shared_ptr<PeerInfo>& peer, const json& j) {
        if (!peer || peer->tcp_fd < 0) return;
        std::string plain = j.dump();
        auto cipher = aes_gcm_encrypt(key_, plain);
        std::string line = base64_encode(cipher) + "\n";
        std::lock_guard<std::mutex> lock(peer->write_mtx);
        size_t total = 0;
        while (total < line.size()) {
            ssize_t sent = send(peer->tcp_fd, line.data() + total, line.size() - total, MSG_NOSIGNAL);
            if (sent <= 0) break;
            total += static_cast<size_t>(sent);
        }
    }

    void broadcast_users() {
        json arr = json::array();
        for (const auto& [name, p] : peers_) {
            arr.push_back({{"name", name}, {"online", p->online}});
        }
        json msg = {{"type", "USERS_LIST"}, {"users", arr}};
        for (const auto& [name, p] : peers_) {
            if (p->online && p->tcp_fd >= 0) {
                send_encrypted(p, msg);
            }
        }
    }

    void udp_loop() {
        char buf[2048];
        while (g_running.load()) {
            sockaddr_in from{};
            socklen_t flen = sizeof(from);
            ssize_t n = recvfrom(udp_fd_, buf, sizeof(buf), 0, reinterpret_cast<sockaddr*>(&from), &flen);
            if (n <= 0) continue;

            char ip_buf[INET_ADDRSTRLEN] = {0};
            inet_ntop(AF_INET, &from.sin_addr, ip_buf, sizeof(ip_buf));
            std::string from_ip(ip_buf);
            uint16_t from_port = ntohs(from.sin_port);

            // Expect encrypted JSON or simple hello
            std::string raw(buf, n);
            // Try decrypt if looks like base64
            std::string plain;
            if (raw.size() > 20) {
                auto decoded = base64_decode(raw);
                plain = aes_gcm_decrypt(key_, decoded);
            }
            if (plain.empty()) {
                // plain text hello for hole punch reply
                plain = raw;
            }

            try {
                if (plain.find('{') != std::string::npos) {
                    auto msg = json::parse(plain);
                    std::string type = msg.value("type", "");
                    std::string name = sanitize_name(msg.value("id", msg.value("from", "")));
                    if (!name.empty()) {
                        std::lock_guard<std::mutex> lock(mtx_);
                        auto it = peers_.find(name);
                        if (it != peers_.end()) {
                            it->second->public_udp_ip = from_ip;
                            it->second->public_udp_port = from_port;
                            log_event("UDP endpoint update for '" + name + "': " + from_ip + ":" + std::to_string(from_port));
                        }
                    }
                    if (type == "UDP_REPLY" || plain.find("UDP_REPLY") != std::string::npos) {
                        log_event("UDP tunnel confirmed from " + from_ip + ":" + std::to_string(from_port));
                    }
                } else if (plain.find("UDP_REPLY") != std::string::npos) {
                    log_event("UDP tunnel confirmed (plain) from " + from_ip + ":" + std::to_string(from_port));
                }
            } catch (...) {}
        }
    }

    void send_udp_test(const std::string& ip, uint16_t port, const std::string& name) {
        if (udp_fd_ < 0) return;
        sockaddr_in dest{};
        dest.sin_family = AF_INET;
        dest.sin_port = htons(port);
        inet_pton(AF_INET, ip.c_str(), &dest.sin_addr);
        std::string msg = "UDP_TEST:" + name;
        sendto(udp_fd_, msg.data(), msg.size(), 0, reinterpret_cast<sockaddr*>(&dest), sizeof(dest));
        log_event("Sent UDP_TEST to " + ip + ":" + std::to_string(port) + " for " + name);
    }

    void handle_client(int fd, std::string remote_ip, uint16_t remote_port) {
        std::string current_user;
        std::string read_buf;
        char tmp[4096];

        while (g_running.load()) {
            ssize_t n = recv(fd, tmp, sizeof(tmp), 0);
            if (n <= 0) break;
            read_buf.append(tmp, static_cast<size_t>(n));

            size_t pos;
            while ((pos = read_buf.find('\n')) != std::string::npos) {
                std::string line = read_buf.substr(0, pos);
                read_buf.erase(0, pos + 1);
                if (!line.empty() && line.back() == '\r') line.pop_back();
                if (line.empty()) continue;

                process_encrypted_message(line, fd, remote_ip, remote_port, current_user);
            }
        }

        if (!current_user.empty()) {
            std::lock_guard<std::mutex> lock(mtx_);
            auto it = peers_.find(current_user);
            if (it != peers_.end() && it->second->tcp_fd == fd) {
                it->second->online = false;
                it->second->tcp_fd = -1;
                log_event("LOGOFF (TCP): '" + current_user + "' disconnected");
                broadcast_users();
            }
        }
        close(fd);
    }

    void process_encrypted_message(const std::string& b64line, int fd, const std::string& remote_ip,
                                   uint16_t remote_port, std::string& current_user) {
        auto decoded = base64_decode(b64line);
        std::string plain = aes_gcm_decrypt(key_, decoded);
        if (plain.empty()) {
            log_event("Decrypt failed from " + remote_ip);
            return;
        }

        try {
            auto msg = json::parse(plain);
            std::string type = msg.value("type", "");
            std::string pass = msg.value("password", "");
            if (pass != password_) {
                // still process if decrypt worked, but log
                log_event("Password mismatch in payload from " + remote_ip);
            }

            std::lock_guard<std::mutex> lock(mtx_);

            if (type == "PING" || type == "REGISTER") {
                std::string name = sanitize_name(msg.value("id", msg.value("name", msg.value("from", ""))));
                std::string local_ip = msg.value("local_ip", "");
                std::string local_netmask = msg.value("local_netmask", "");
                uint16_t local_udp_port = static_cast<uint16_t>(msg.value("local_udp_port", 0));

                if (name.empty()) {
                    auto info = std::make_shared<PeerInfo>();
                    info->tcp_fd = fd;
                    send_encrypted(info, {{"type", "ERROR"}, {"reason", "Invalid ID/name"}});
                    return;
                }

                // Persist every successful registration/PING using one JSON file per user.
                if (!save_persisted_user(name, local_ip, local_netmask, local_udp_port)) {
                    auto error_peer = std::make_shared<PeerInfo>();
                    error_peer->tcp_fd = fd;
                    send_encrypted(error_peer, {
                        {"type", "ERROR"},
                        {"reason", "Could not save user registration"}
                    });
                    return;
                }

                auto& info = peers_[name];
                if (!info) info = std::make_shared<PeerInfo>();
                info->tcp_fd = fd;
                info->tcp_ip = remote_ip;
                info->tcp_port = remote_port;
                info->local_ip = local_ip;
                info->local_netmask = local_netmask;
                if (local_udp_port > 0) info->local_udp_port = local_udp_port;
                info->online = true;
                info->last_ping = std::chrono::steady_clock::now();
                current_user = name;

                send_encrypted(info, {{"type", "PONG"}, {"name", name}, {"status", "ok"}});
                log_event("PING/LOGON: '" + name + "' from " + remote_ip + " local=" + local_ip + "/" + local_netmask);
                broadcast_users();
            }
            else if (type == "GET_USERS") {
                json arr = json::array();
                for (const auto& [name, p] : peers_) {
                    arr.push_back({{"name", name}, {"online", p->online}});
                }
                auto it = peers_.find(current_user);
                if (it != peers_.end()) {
                    send_encrypted(it->second, {{"type", "USERS_LIST"}, {"users", arr}});
                }
            }
            else if (type == "CALL_REQUEST") {
                std::string from = sanitize_name(msg.value("from", ""));
                std::string to = sanitize_name(msg.value("to", ""));
                auto f_it = peers_.find(from);
                auto t_it = peers_.find(to);

                if (f_it == peers_.end() || t_it == peers_.end() || !t_it->second->online) {
                    if (f_it != peers_.end())
                        send_encrypted(f_it->second, {{"type", "ERROR"}, {"reason", "User offline or not found"}});
                    return;
                }

                // Notify callee of incoming call
                send_encrypted(t_it->second, {
                    {"type", "RINGING"},
                    {"from", from},
                    {"to", to}
                });
                log_event("RINGING: '" + from + "' calling '" + to + "'");
            }
            else if (type == "CALL_ACCEPT") {
                std::string from = sanitize_name(msg.value("from", "")); // callee accepting
                std::string to = sanitize_name(msg.value("to", ""));     // original caller
                auto f_it = peers_.find(from); // callee
                auto t_it = peers_.find(to);   // caller

                if (f_it == peers_.end() || t_it == peers_.end() || !t_it->second->online) {
                    return;
                }

                bool same = are_on_same_subnet(f_it->second, t_it->second);
                if (same) {
                    send_encrypted(t_it->second, {
                        {"type", "P2P_CONNECT"},
                        {"mode", "direct"},
                        {"peer", from},
                        {"ip", f_it->second->local_ip},
                        {"port", f_it->second->local_udp_port}
                    });
                    send_encrypted(f_it->second, {
                        {"type", "P2P_CONNECT"},
                        {"mode", "direct"},
                        {"peer", to},
                        {"ip", t_it->second->local_ip},
                        {"port", t_it->second->local_udp_port}
                    });
                    log_event("DIRECT LAN call accepted: " + to + " <-> " + from);
                } else {
                    if (!f_it->second->public_udp_ip.empty() && f_it->second->public_udp_port > 0)
                        send_udp_test(f_it->second->public_udp_ip, f_it->second->public_udp_port, from);
                    if (!t_it->second->public_udp_ip.empty() && t_it->second->public_udp_port > 0)
                        send_udp_test(t_it->second->public_udp_ip, t_it->second->public_udp_port, to);

                    send_encrypted(t_it->second, {
                        {"type", "P2P_CONNECT"},
                        {"mode", "punch"},
                        {"peer", from},
                        {"ip", f_it->second->public_udp_ip},
                        {"port", f_it->second->public_udp_port}
                    });
                    send_encrypted(f_it->second, {
                        {"type", "P2P_CONNECT"},
                        {"mode", "punch"},
                        {"peer", to},
                        {"ip", t_it->second->public_udp_ip},
                        {"port", t_it->second->public_udp_port}
                    });
                    log_event("NAT HOLE PUNCH call accepted: " + to + " <-> " + from);
                }
            }
            else if (type == "CALL_END") {
                std::string from = sanitize_name(msg.value("from", ""));
                std::string to = sanitize_name(msg.value("to", ""));
                auto t_it = peers_.find(to);
                if (t_it != peers_.end() && t_it->second->online)
                    send_encrypted(t_it->second, {{"type", "CALL_END"}, {"from", from}});
                log_event("CALL ENDED: " + from + " -> " + to);
            }
            else if (type == "CHAT") {
                std::string from = sanitize_name(msg.value("from", ""));
                std::string to = sanitize_name(msg.value("to", ""));
                auto t_it = peers_.find(to);
                if (t_it != peers_.end() && t_it->second->online)
                    send_encrypted(t_it->second, msg); // forward encrypted chat
            }
        } catch (const std::exception& e) {
            std::cerr << "Process error: " << e.what() << "\n";
        }
    }

    static bool parse_ipv4(const std::string& text, uint32_t& host_value) {
        in_addr address{};
        if (inet_pton(AF_INET, text.c_str(), &address) != 1) return false;
        host_value = ntohl(address.s_addr);
        return true;
    }

    static bool are_on_same_subnet(const std::shared_ptr<PeerInfo>& a,
                                   const std::shared_ptr<PeerInfo>& b) {
        if (!a || !b || a->local_ip.empty() || b->local_ip.empty()) return false;
        if (a->local_netmask.empty() || b->local_netmask.empty()) return false;

        uint32_t ip_a = 0, ip_b = 0, mask_a = 0, mask_b = 0;
        if (!parse_ipv4(a->local_ip, ip_a) || !parse_ipv4(b->local_ip, ip_b)) return false;
        if (!parse_ipv4(a->local_netmask, mask_a) || !parse_ipv4(b->local_netmask, mask_b)) return false;

        if (mask_a != mask_b) return false;
        return (ip_a & mask_a) == (ip_b & mask_a);
    }
};

int main(int argc, char* argv[]) {
    install_signal_handlers();

    unsigned short tcp_port = 8084;
    std::string password = "marius_1";

    for (int i = 1; i < argc; ++i) {
        std::string arg = argv[i];
        if (arg.rfind("tcp_port=", 0) == 0 || arg.rfind("port=", 0) == 0 || arg.rfind("tcp=", 0) == 0) {
            try {
                std::string val = arg.substr(arg.find('=') + 1);
                int parsed = std::stoi(val);
                if (parsed > 0 && parsed <= 65535) tcp_port = static_cast<unsigned short>(parsed);
            } catch (...) {}
        } else if (arg.rfind("password=", 0) == 0) {
            password = arg.substr(9);
        }
    }

    try {
        log_event("Starting encrypted TCP control + UDP hole-punch relay on port " + std::to_string(tcp_port) +
                  " | Password: " + password);
        TcpPeerPairingServer server(tcp_port, password);
        server.run();
        return 0;
    } catch (const std::exception& e) {
        std::cerr << "Fatal: " << e.what() << "\n";
        return 1;
    }
}



package com.ghitara.cam.network

import android.content.Context
import android.os.Environment
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.cio.*
import io.ktor.server.engine.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.request.*
import io.ktor.utils.io.*
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

class LocalWebServer(
    private val context: Context,
    private val port: Int,
    private val cameraId: String,
    private val authToken: String // Authentication token
) {
    private var server: ApplicationEngine? = null
    val isPreviewStreaming = AtomicBoolean(true)
    val latestJpegFrame = AtomicReference<ByteArray?>(null)

    fun start() {
        stop()
        server = embeddedServer(CIO, port = port, host = "0.0.0.0") {
            routing {
                get("/") {
                    if (call.request.cookies["TeleFonCamSession"] != authToken) {
                        call.respondText(buildLoginHtml(), ContentType.Text.Html, HttpStatusCode.Unauthorized)
                    } else {
                        call.respondText(buildDashboardHtml(), ContentType.Text.Html)
                    }
                }

                post("/api/stream/start") {
                    if (call.request.cookies["TeleFonCamSession"] != authToken) {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@post
                    }
                    isPreviewStreaming.set(true)
                    call.respondText("""{"streaming":true}""", ContentType.Application.Json)
                }

                post("/api/stream/stop") {
                    if (call.request.cookies["TeleFonCamSession"] != authToken) {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@post
                    }
                    isPreviewStreaming.set(false)
                    call.respondText("""{"streaming":false}""", ContentType.Application.Json)
                }

                get("/api/videos") {
                    if (call.request.cookies["TeleFonCamSession"] != authToken) {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@get
                    }
                    val dir = getVideosDir()
                    val files = dir.listFiles { f -> f.extension.equals("mp4", true) }
                        ?.sortedByDescending { it.lastModified() }
                        ?.map { """{"name":"${it.name}","size":${it.length()}}""" }
                        ?: emptyList()
                    call.respondText("[${files.joinToString(",")}]", ContentType.Application.Json)
                }

                get("/videos/{name}") {
                    if (call.request.cookies["TeleFonCamSession"] != authToken) {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@get
                    }
                    val name = call.parameters["name"] ?: return@get call.respond(HttpStatusCode.BadRequest)
                    if (name.contains("..") || name.contains("/") || name.contains("\\\\")) {
                        return@get call.respond(HttpStatusCode.Forbidden)
                    }
                    val file = File(getVideosDir(), name)
                    if (!file.exists()) {
                        return@get call.respond(HttpStatusCode.NotFound)
                    }
                    call.respondFile(file)
                }

                get("/stream.mjpeg") {
                    if (call.request.cookies["TeleFonCamSession"] != authToken) {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@get
                    }
                    call.respondBytesWriter(
                        contentType = ContentType.parse("multipart/x-mixed-replace; boundary=frame")
                    ) {
                        while (true) {
                            if (isPreviewStreaming.get()) {
                                val frame = latestJpegFrame.get()
                                if (frame != null) {
                                    writeStringUtf8("--frame\r\nContent-Type: image/jpeg\r\nContent-Length: ${frame.size}\r\n\r\n")
                                    writeFully(frame, 0, frame.size)
                                    writeStringUtf8("\r\n")
                                    flush()
                                }
                            }
                            delay(125)
                        }
                    }
                }

                get("/login") {
                    call.respondText(buildLoginHtml(), ContentType.Text.Html)
                }

                post("/login") {
                    val password = call.receiveParameters()["password"]
                    if (password == authToken) {
                        call.response.cookies.append("TeleFonCamSession", authToken, path = "/")
                        call.respondRedirect("/")
                    } else {
                        call.respondText(buildLoginHtml(true), ContentType.Text.Html)
                    }
                }

                post("/api/videos/delete") {
                    if (call.request.cookies["TeleFonCamSession"] != authToken) {
                        call.respond(HttpStatusCode.Unauthorized)
                        return@post
                    }
                    val name = call.receiveParameters()["name"] ?: return@post call.respond(HttpStatusCode.BadRequest)
                    if (name.contains("..") || name.contains("/") || name.contains("\\\\")) {
                        return@post call.respond(HttpStatusCode.Forbidden)
                    }
                    val file = File(getVideosDir(), name)
                    val deleted = file.exists() && file.delete()
                    call.respondText("""{"deleted":$deleted}""", ContentType.Application.Json)
                }
            }
        }.start(wait = false)
    }

    fun stop() {
        server?.stop(500, 1000)
        server = null
    }

    fun getVideosDir(): File {
        val root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES)
            .takeIf { it.exists() || it.mkdirs() }
            ?: context.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
        val dir = File(root, "TeleFonCamRecordings")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun buildLoginHtml(invalid: Boolean = false): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8"><meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>TeleFonCam Login</title>
<style>
body{font-family:system-ui,sans-serif;background:#0f172a;color:#f8fafc;margin:0;min-height:100vh;display:grid;place-items:center}
form{background:#1e293b;padding:24px;border-radius:12px;width:min(360px,calc(100% - 48px));box-sizing:border-box}
input,button{width:100%;box-sizing:border-box;padding:12px;margin-top:10px;border-radius:6px;border:0;font-size:16px}
button{background:#38bdf8;color:#0f172a;font-weight:bold}.error{color:#f87171}
</style></head>
<body><form method="POST" action="/login"><h2>TeleFonCam</h2>
${if (invalid) "<p class='error'>Incorrect password</p>" else ""}
<input type="password" name="password" placeholder="Password" required autofocus>
<button type="submit">Sign in</button></form></body></html>
""".trimIndent()

    private fun buildDashboardHtml(): String = """
<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="UTF-8">
<meta name="viewport" content="width=device-width, initial-scale=1.0">
<title>Camera: $cameraId</title>
<style>
  body { font-family: system-ui, sans-serif; background: #0f172a; color: #f8fafc; margin: 0; padding: 20px; }
  .container { max-width: 900px; margin: auto; }
  .card { background: #1e293b; border-radius: 10px; padding: 16px; margin-bottom: 20px; }
  img, video { width: 100%; max-height: 480px; background: #000; border-radius: 8px; object-fit: contain; }
  .controls { display: flex; gap: 10px; margin-top: 12px; }
  button { padding: 10px 16px; border: none; border-radius: 6px; font-weight: bold; cursor: pointer; color: white; }
  .btn-start { background: #16a34a; }
  .btn-stop { background: #dc2626; }
  .btn-refresh { background: #0284c7; }
  ul { list-style: none; padding: 0; }
  li { padding: 10px; background: #334155; margin-bottom: 8px; border-radius: 6px; cursor: pointer; display: flex; justify-content: space-between; }
  li:hover { background: #475569; }
  .btn-delete { background: #dc2626; padding: 8px 12px; margin-left: 10px; }
</style>
</head>
<body>
<div class="container">
  <h2>Live Camera: $cameraId</h2>
  <div class="card">
    <img id="liveImg" src="stream.mjpeg" alt="Live Stream Stopped" />
    <div class="controls">
      <button class="btn-start" onclick="toggleStream(true)">Start Preview</button>
      <button class="btn-stop" onclick="toggleStream(false)">Stop Preview</button>
    </div>
  </div>

  <div class="card">
    <h3>Recorded Motion Clips</h3>
    <video id="player" controls style="display:none; margin-bottom: 12px;"></video>
    <button class="btn-refresh" onclick="loadVideos()" style="margin-bottom:10px;">Refresh List</button>
    <ul id="videoList"></ul>
  </div>
</div>

<script>
function toggleStream(active) {
  fetch(active ? 'api/stream/start' : 'api/stream/stop', { method: 'POST' })
    .then(() => {
      const img = document.getElementById('liveImg');
      img.src = active ? ('stream.mjpeg?t=' + Date.now()) : '';
    });
}

function loadVideos() {
  fetch('api/videos')
    .then(r => r.json())
    .then(list => {
      const ul = document.getElementById('videoList');
      ul.innerHTML = '';
      if (list.length === 0) {
        ul.innerHTML = '<li>No recordings found yet.</li>';
        return;
      }
      list.forEach(v => {
        const li = document.createElement('li');
        const kb = Math.round(v.size / 1024);
        li.innerHTML = '<span>' + v.name + '</span><span>' + kb + ' KB</span>';
        li.onclick = () => {
          const player = document.getElementById('player');
          player.style.display = 'block';
          player.src = 'videos/' + encodeURIComponent(v.name);
          player.play();
        };
        const deleteButton = document.createElement('button');
        deleteButton.className = 'btn-delete';
        deleteButton.innerText = 'Delete';
        deleteButton.onclick = (e) => {
          e.stopPropagation();
          if (confirm('Are you sure you want to delete this recording?')) {
            fetch('api/videos/delete', {
              method: 'POST',
              body: new URLSearchParams({ name: v.name })
            })
            .then(r => r.json())
            .then(result => {
              if (result.deleted) {
                loadVideos();
              } else {
                alert('Failed to delete the recording.');
              }
            });
          }
        };
        li.appendChild(deleteButton);
        ul.appendChild(li);
      });
    });
}
loadVideos();
</script>
</body>
</html>
""".trimIndent()
}

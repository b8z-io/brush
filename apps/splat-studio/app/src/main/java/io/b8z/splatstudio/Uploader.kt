package io.b8z.splatstudio

import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Streams a capture zip or a splat .ply to a `splatkit serve` inbox: POST <server>/upload?name=<name>. */
object Uploader {
    fun upload(server: String, zip: File, progress: (Long, Long) -> Unit): String {
        val base = server.trim().trimEnd('/').let { if (it.startsWith("http")) it else "http://$it" }
        val name = URLEncoder.encode(zip.nameWithoutExtension, "UTF-8")
        val conn = URL("$base/upload?name=$name").openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 10_000
        conn.readTimeout = 600_000
        conn.setRequestProperty("Content-Type", if (zip.extension.equals("zip", true)) "application/zip" else "application/octet-stream")
        val total = zip.length()
        conn.setFixedLengthStreamingMode(total)
        conn.outputStream.use { out ->
            FileInputStream(zip).use { inp ->
                val buf = ByteArray(1 shl 16)
                var sent = 0L
                while (true) {
                    val n = inp.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    sent += n
                    progress(sent, total)
                }
            }
        }
        val code = conn.responseCode
        val body = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.readText() ?: ""
        conn.disconnect()
        if (code !in 200..299) throw RuntimeException("server said $code: $body")
        return body
    }
}

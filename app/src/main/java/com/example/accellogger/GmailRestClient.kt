package com.example.accellogger

import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

class GmailApiException(val statusCode: Int, message: String) : IOException(message)

class GmailRestClient(private val accessToken: String) {

    fun sendMimeMessage(writeBody: (OutputStream) -> Unit): String {
        val connection = URL(UPLOAD_SEND_ENDPOINT).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.setRequestProperty("Authorization", "Bearer $accessToken")
            connection.setRequestProperty("Content-Type", "message/rfc822")
            connection.setRequestProperty("Accept", "application/json")
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setChunkedStreamingMode(0)
            connection.doOutput = true

            connection.outputStream.use(writeBody)

            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                val errorDetail = runCatching {
                    connection.errorStream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                }.getOrNull()
                throw GmailApiException(
                    responseCode,
                    "Gmail API request failed ($responseCode): ${errorDetail ?: connection.responseMessage}",
                )
            }

            val responseBody = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            return JSONObject(responseBody).getString("id")
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        private const val UPLOAD_SEND_ENDPOINT =
            "https://gmail.googleapis.com/upload/gmail/v1/users/me/messages/send?uploadType=media"
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
    }
}
package com.example.accellogger

import java.io.FilterOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64

class EmailAttachmentTooLargeException : IOException("Total email attachment size exceeds the configured limit")

data class StreamingEmailAttachment(
    val fileName: String,
    val mimeType: String,
    val openStream: () -> InputStream?,
)

object MimeEmailBuilder {

    fun writeRawMimeMessage(
        from: String,
        recipients: List<String>,
        subject: String,
        bodyText: String,
        attachments: List<StreamingEmailAttachment>,
        output: OutputStream,
        boundary: String = "accellogger-${System.currentTimeMillis()}",
        maxTotalRawBytes: Long = DEFAULT_MAX_TOTAL_RAW_BYTES,
    ) {
        require(maxTotalRawBytes >= 0L)
        val safeBoundary = sanitizeBoundary(boundary).ifBlank { "accellogger-boundary" }
        writeUtf8(output, "From: ${sanitizeHeaderValue(from)}\r\n")
        writeUtf8(output, "To: ${recipients.joinToString(", ") { sanitizeHeaderValue(it) }}\r\n")
        writeUtf8(output, "Subject: ${sanitizeHeaderValue(subject)}\r\n")
        writeUtf8(output, "MIME-Version: 1.0\r\n")
        writeUtf8(output, "Content-Type: multipart/mixed; boundary=\"$safeBoundary\"\r\n\r\n")
        writeUtf8(output, "--$safeBoundary\r\n")
        writeUtf8(output, "Content-Type: text/plain; charset=UTF-8\r\n")
        writeUtf8(output, "Content-Transfer-Encoding: 8bit\r\n\r\n")
        writeUtf8(output, normalizeLineEndings(bodyText))
        writeUtf8(output, "\r\n")

        var totalRawBytes = 0L
        attachments.forEach { attachment ->
            val fileName = sanitizeFileName(attachment.fileName)
            val mimeType = sanitizeMimeType(attachment.mimeType)
            writeUtf8(output, "--$safeBoundary\r\n")
            writeUtf8(output, "Content-Type: $mimeType; name=\"$fileName\"\r\n")
            writeUtf8(output, "Content-Transfer-Encoding: base64\r\n")
            writeUtf8(output, "Content-Disposition: attachment; filename=\"$fileName\"\r\n\r\n")

            val input = try {
                attachment.openStream()
                    ?: throw IOException("Unable to open attachment ${attachment.fileName}")
            } catch (error: IOException) {
                throw error
            } catch (error: Exception) {
                throw IOException("Unable to open attachment ${attachment.fileName}", error)
            }
            input.use { attachmentInput ->
                Base64.getMimeEncoder(76, CRLF_BYTES)
                    .wrap(NonClosingOutputStream(output))
                    .use { encodedOutput ->
                        val buffer = ByteArray(COPY_BUFFER_SIZE)
                        while (true) {
                            val bytesRead = attachmentInput.read(buffer)
                            if (bytesRead < 0) {
                                break
                            }
                            if (bytesRead == 0) {
                                continue
                            }
                            if (bytesRead.toLong() > maxTotalRawBytes - totalRawBytes) {
                                throw EmailAttachmentTooLargeException()
                            }
                            totalRawBytes += bytesRead
                            encodedOutput.write(buffer, 0, bytesRead)
                        }
                    }
            }
            writeUtf8(output, "\r\n")
        }

        writeUtf8(output, "--$safeBoundary--\r\n")
        output.flush()
    }

    private fun sanitizeHeaderValue(value: String): String {
        return value.replace("\r", "").replace("\n", "")
    }

    private fun normalizeLineEndings(value: String): String {
        return value.replace("\r\n", "\n")
            .replace("\r", "\n")
            .replace("\n", "\r\n")
    }

    private fun sanitizeBoundary(value: String): String {
        return value.filter { it in BOUNDARY_ALLOWED_CHARS }
    }

    private fun sanitizeMimeType(value: String): String {
        val parts = sanitizeHeaderValue(value).split('/')
        if (parts.size != 2 || parts.any { part ->
                part.isEmpty() || part.any { character ->
                    !(character in 'A'..'Z' || character in 'a'..'z' || character in '0'..'9' ||
                        character in MIME_TOKEN_SPECIALS)
                }
            }) {
            return "application/octet-stream"
        }
        return parts.joinToString("/")
    }

    private fun sanitizeFileName(fileName: String): String {
        val safeFileName = fileName
            .filter { it >= ' ' && it != '\u007f' }
            .replace("/", "_")
            .replace("\\", "_")
            .replace("\"", "\\\"")
        return safeFileName.ifBlank { "attachment" }
    }

    private fun writeUtf8(output: OutputStream, value: String) {
        output.write(value.toByteArray(Charsets.UTF_8))
    }

    private class NonClosingOutputStream(output: OutputStream) : FilterOutputStream(output) {
        override fun close() {
            flush()
        }
    }

    private val CRLF_BYTES = "\r\n".toByteArray(Charsets.US_ASCII)

    private const val COPY_BUFFER_SIZE = 8 * 1024
    private const val DEFAULT_MAX_TOTAL_RAW_BYTES = 18L * 1024L * 1024L
    private const val BOUNDARY_ALLOWED_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789'()+_,-./:=?"
    private const val MIME_TOKEN_SPECIALS = "!#$%&'*+-.^_`|~"
}
package com.khosravi.devin.present.core.ext

import android.annotation.SuppressLint
import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import okio.IOException
import java.io.BufferedWriter
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.text.DecimalFormat
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

fun Context.tmpFileForCache(name: String): File {
    val imagePath = File(cacheDir, "/temp_shared")
    if (!imagePath.exists()) {
        imagePath.mkdir()
    }
    return File(imagePath, name)
}

fun Context.toUriByFileProvider(file: File): Uri {
    return FileProvider.getUriForFile(this, "com.khosravi.devin.present.fileprovider", file)
}

@SuppressLint("Recycle")
fun ContentResolver.writeTextToUri(uri: Uri, text: String): Boolean {
    try {
        val outputStream = openOutputStream(uri) ?: return false
        outputStream.writeTextAndClose(text)
        return true
    } catch (e: FileNotFoundException) {
        e.printStackTrace()
        return false
    }
}

fun InputStream.readTextAndClose(): String {
    return this.bufferedReader(Charsets.UTF_8).use { it.readText() }
}

fun OutputStream.writeTextAndClose(text: String) {
    val bw = BufferedWriter(OutputStreamWriter(this))
    bw.write(text)
    bw.flush()
    bw.close()
}

/**
 * Zips multiple files into one zip file.
 *
 * @param filesToZip List of files to include in the zip.
 * @param zipFile The output zip file.
 * @throws IOException If an I/O error occurs.
 */
@Throws(IOException::class)
fun zipFiles(filesToZip: List<File>, zipFile: File) {
    val buffer = ByteArray(1024)

    FileOutputStream(zipFile).use { fos ->
        ZipOutputStream(fos).use { zos ->
            for (file in filesToZip) {
                FileInputStream(file).use { fis ->
                    val zipEntry = ZipEntry(file.name)
                    zos.putNextEntry(zipEntry)
                    var length: Int
                    while (fis.read(buffer).also { length = it } > 0) {
                        zos.write(buffer, 0, length)
                    }
                    zos.closeEntry()
                }
            }
        }
    }
}

fun copyFileToOutputStream(file: File, outputStream: OutputStream) {
    FileInputStream(file).use { inputStream ->
        val buffer = ByteArray(1024) // Buffer size
        var bytesRead: Int

        // Read from the file and write to the OutputStream
        while (inputStream.read(buffer).also { bytesRead = it } != -1) {
            outputStream.write(buffer, 0, bytesRead)
        }
    }
}

/**
 * Converts a file size in bytes to a human-readable string (e.g., 100 KB, 1.5 MB).
 * @param size The file size in bytes (Long).
 * @return The formatted human-readable size string.
 */
fun File.formatFileSize(): String {
    val size: Long = this.length()
    if (size <= 0) return "0 Bytes"

    val units = arrayOf("Bytes", "KB", "MB", "GB", "TB")
    val digitGroups = (Math.log10(size.toDouble()) / Math.log10(1000.0)).toInt()

    // Using DecimalFormat for one decimal place precision
    val df = DecimalFormat("#,##0.#")

    // The formula is size / 1000^digitGroups
    val formattedSize = df.format(size / Math.pow(1000.0, digitGroups.toDouble()))

    return "$formattedSize ${units[digitGroups]}"
}

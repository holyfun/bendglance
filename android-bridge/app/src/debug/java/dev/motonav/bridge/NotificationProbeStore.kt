package dev.motonav.bridge

import java.io.File
import org.json.JSONObject
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class NotificationProbeStore(private val root: File) {
    /** Called only by the probe's single writer, including export barriers. */
    fun write(record: JSONObject, files: Map<String,ByteArray>) {
        val targets=files.map { (name,bytes) ->
            val target=File(root,name).canonicalFile
            require(target.path.startsWith(root.canonicalPath+File.separator)) { "Unsafe artifact path" }
            target to bytes
        }
        root.mkdirs()
        targets.forEach { (file,bytes) -> file.parentFile?.mkdirs();file.writeBytes(bytes) }
        File(root,"notifications.jsonl").appendText(record.toString()+"\n")
    }
    fun health(value: JSONObject) {
        root.mkdirs();File(root,"health.json").writeText(value.toString(2))
        value.optString("runId").takeIf { it.isNotBlank() }?.let {
            File(root,"health_${NotificationProbeCodec.safeName(it)}.json").writeText(value.toString(2))
        }
    }
    fun export(destination: File) {
        require(!destination.canonicalPath.startsWith(root.canonicalPath+File.separator)) { "Export must be outside capture data" }
        root.mkdirs();destination.parentFile?.mkdirs()
        ZipOutputStream(destination.outputStream()).use { zip ->
            root.walkTopDown().filter { it.isFile }.sortedBy { it.relativeTo(root).path }.forEach { file ->
                zip.putNextEntry(ZipEntry(file.relativeTo(root).invariantSeparatorsPath))
                file.inputStream().use { it.copyTo(zip) };zip.closeEntry()
            }
        }
    }
}

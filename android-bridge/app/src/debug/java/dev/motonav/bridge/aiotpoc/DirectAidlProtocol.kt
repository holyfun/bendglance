package dev.motonav.bridge.aiotpoc

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.json.JSONArray
import org.json.JSONObject

enum class AidlFailureKind {
    SERVICE_NOT_ACCESSIBLE, BINDER_CONTRACT_MISMATCH, AUTH_REJECTED,
    LISTENER_REJECTED, CALLBACK_FORMAT_UNKNOWN
}
enum class AidlStage {
    CALLBACK_RECEIVED, QUEUE_ACCEPTED, QUEUE_REJECTED,
    FD_READ_FAILED, FD_READ_TIMEOUT, DECRYPT_FAILED, ENVELOPE_INVALID,
    PAYLOAD_PARSE_FAILED, TYPE4_PARSED, CALLBACK_REJECTED_STALE, CALLBACK_REJECTED_UID,
    WORKER_STARTED, WORKER_FINISHED, WORKER_TERMINATED, CALLBACK_JOB_FAILED, CALLBACK_REMOTE_ERROR,
    ROUTE_QUEUE_ACCEPTED, ROUTE_QUEUE_REJECTED, ROUTE_WORKER_UNAVAILABLE,
    ROUTE_WORKER_STARTED, ROUTE_WORKER_FINISHED, ROUTE_PARSER_CLOSED,
    ROUTE_PARSED, ROUTE_PARSE_FAILED, ROUTE_REJECTED_STALE,
    LOCAL_INVALIDATED, UNBIND_RETURNED, UNBIND_FAILED,
    UNREGISTER_PENDING, UNREGISTER_STARTED, UNREGISTER_TRUE, UNREGISTER_FALSE, UNREGISTER_EXCEPTION,
    UNREGISTER_BINDER_DEAD, UNREGISTER_NO_REMOTE, UNREGISTER_NOT_REQUIRED,
    UNREGISTER_QUEUE_REJECTED, SERVICE_DISCONNECTED, BINDING_DIED, BINDER_DIED, NULL_BINDING
}
class AidlFailure(val kind: AidlFailureKind, val code: Int? = null, val stage: AidlStage? = null) :
    Exception(stage?.name ?: kind.name)
class DirectToken(val value: String, val expirationMs: Long) {
    override fun toString() = "DirectToken(REDACTED)"
}
data class LaneQueryContext(val navigationGeneration: Long, val laneRevision: Long)
data class DirectEvent(val type: Int, val type4Json: String?, val stateJson: String? = null,
    val queryContext: LaneQueryContext? = null, val route: RouteGeometry? = null,
    val roadlinks: RouteRoadlinks? = null) {
    override fun toString() = "DirectEvent(type=$type)"
}
enum class QueryOutcome { ACCEPTED, AUTH_PENDING }

/** Independent decoder for the observed JSON wire format, not an AIoT PB decoder. */
object DirectAidlProtocol {
    const val MAX_BYTES = 1024 * 1024

    fun authenticate(raw: String?, nowMs: Long): DirectToken {
        val root = objectFrom(raw, AidlFailureKind.BINDER_CONTRACT_MISMATCH)
        if (root.optString("status") == "error") {
            throw AidlFailure(AidlFailureKind.AUTH_REJECTED, errorCode(root))
        }
        val data = root.optJSONObject("data")
        val token = data?.opt("token") as? String
        val expiry = data?.opt("expiration") as? Number
        if (root.optString("status") != "success" || token.isNullOrBlank() || expiry == null) {
            throw AidlFailure(AidlFailureKind.BINDER_CONTRACT_MISMATCH)
        }
        if (expiry.toLong() <= nowMs) throw AidlFailure(AidlFailureKind.AUTH_REJECTED)
        return DirectToken(token, expiry.toLong())
    }

    fun queryOutcome(raw: String?): QueryOutcome {
        val root = objectFrom(raw, AidlFailureKind.BINDER_CONTRACT_MISMATCH)
        if (root.optString("status") == "success") return QueryOutcome.ACCEPTED
        if (root.optString("status") == "error") {
            val code = errorCode(root)
            if (code == 1202) return QueryOutcome.AUTH_PENDING
            val kind = if (code in 1200..1206) AidlFailureKind.AUTH_REJECTED
                else AidlFailureKind.BINDER_CONTRACT_MISMATCH
            throw AidlFailure(kind, code)
        }
        throw AidlFailure(AidlFailureKind.BINDER_CONTRACT_MISMATCH)
    }

    fun query(command: Int, token: DirectToken, requestId: Int): String {
        require(command == 5 || command == 7)
        return JSONObject().put("cmd", command).put("requestId", requestId)
            .put("token", token.value).toString()
    }

    internal fun snapshotRequestId(raw: String?): Int? {
        val value = try { objectFrom(raw, AidlFailureKind.CALLBACK_FORMAT_UNKNOWN).opt("requestId") }
            catch (_: AidlFailure) { return null }
        return when (value) {
            is String -> value.toIntOrNull()?.takeIf { it > 0 }
            is Number -> value.toDouble().takeIf {
                it.isFinite() && it >= 1 && it <= Int.MAX_VALUE && it % 1 == 0.0
            }?.toInt()
            else -> null
        }
    }

    fun callbacks(raw: String, captureCrossData: Boolean = false, maxContainers: Int = 512): List<DirectEvent> {
        var stage = AidlStage.ENVELOPE_INVALID
        return try {
            var root = objectFrom(raw, AidlFailureKind.CALLBACK_FORMAT_UNKNOWN, maxContainers)
            if (root.opt("encrypted") == true) {
                stage = AidlStage.DECRYPT_FAILED
                val plain = decrypt(root.getString("content"))
                stage = AidlStage.ENVELOPE_INVALID
                root = objectFrom(plain, AidlFailureKind.CALLBACK_FORMAT_UNKNOWN, maxContainers)
            }
            if (root.optString("status") == "error") {
                stage = AidlStage.CALLBACK_REMOTE_ERROR
                val code = errorCode(root)
                throw AidlFailure(if (code == 1203) AidlFailureKind.AUTH_REJECTED
                    else AidlFailureKind.CALLBACK_FORMAT_UNKNOWN, code)
            }
            val entries = when (val data = root.opt("datas")) {
                is String -> JSONArray(data)
                is JSONArray -> data
                else -> throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN)
            }
            if (entries.length() > 128) throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN)
            stage = AidlStage.PAYLOAD_PARSE_FAILED
            (0 until entries.length()).map { index ->
                val event = entries.getJSONObject(index)
                val type = event.opt("type") as? Int
                    ?: throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN)
                // Location is a navigation-session activity signal, never a source of guidance fields.
                val payload = if (type == 4 || type == 200) when (val data = event.opt("data")) {
                    is JSONObject -> data.toString()
                    is String -> objectFrom(data, AidlFailureKind.CALLBACK_FORMAT_UNKNOWN).toString()
                    else -> throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN)
                } else null
                val location = if (type == 16) when (val data = event.opt("data")) {
                    is JSONObject -> data
                    is String -> try { JSONObject(data) } catch (_: Exception) { null }
                    else -> null
                }?.takeIf { it.length() > 0 }?.toString() else null
                val adjunct = if (type in setOf(2, 5, 12, 14, 20, 21, 23) ||
                    (captureCrossData && type !in setOf(4, 16, 200))) when (val data = event.opt("data")) {
                    is JSONObject -> data.toString()
                    is String -> data
                    is JSONArray -> if (captureCrossData) data.toString() else null
                    else -> null
                } else null
                DirectEvent(type, payload.takeIf { type == 4 },
                    if (type == 16) location else if (type == 200) payload else adjunct)
            }
        } catch (failure: AidlFailure) {
            throw AidlFailure(failure.kind, failure.code, stage)
        } catch (_: Exception) {
            throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN, stage = stage)
        }
    }

    fun readUtf8(input: InputStream, beforeRead: () -> Unit): String = readUtf8(input, beforeRead, null)

    fun readUtf8(input: InputStream, beforeRead: () -> Unit, onBytes: ((ByteArray, Boolean) -> Unit)?): String {
        val output = ByteArrayOutputStream()
        var emitted = false
        fun emit(complete: Boolean) {
            if (!emitted && onBytes != null) {
                emitted = true
                onBytes(output.toByteArray(), complete)
            }
        }
        return try {
            val buffer = ByteArray(8192)
            while (true) {
                beforeRead()
                val count = input.read(buffer)
                if (count < 0) break
                if (output.size() + count > MAX_BYTES) {
                    emit(false)
                    throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN)
                }
                output.write(buffer, 0, count)
            }
            val bytes = output.toByteArray()
            if (onBytes != null) {
                emitted = true
                onBytes(bytes, true)
            }
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        } catch (failure: AidlFailure) {
            emit(false)
            throw AidlFailure(failure.kind, failure.code, failure.stage ?: AidlStage.FD_READ_FAILED)
        } catch (_: Exception) {
            emit(false)
            throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN, stage = AidlStage.FD_READ_FAILED)
        }
    }

    fun readUtf8(input: InputStream): String = readUtf8(input) { }

    private fun objectFrom(raw: String?, kind: AidlFailureKind, maxContainers: Int = 512): JSONObject {
        if (raw == null || raw.length > MAX_BYTES || raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES ||
            raw.count { it == '{' || it == '[' } > maxContainers) throw AidlFailure(kind)
        return try { JSONObject(raw) } catch (_: Exception) { throw AidlFailure(kind) }
    }

    private fun errorCode(root: JSONObject): Int? = (root.opt("errorCode") as? Number)?.toInt()

    private fun decrypt(content: String): String {
        if (content.length > MAX_BYTES) throw AidlFailure(AidlFailureKind.CALLBACK_FORMAT_UNKNOWN)
        val packet = ByteBuffer.wrap(Base64.getDecoder().decode(content.filterNot { it.isWhitespace() }))
        fun readPart(maximum: Int): ByteArray {
            require(packet.remaining() >= 4)
            val size = packet.int
            require(size in 1..maximum && size <= packet.remaining())
            return ByteArray(size).also { packet.get(it) }
        }
        val aad = readPart(4096)
        val key = readPart(32)
        require(key.size in setOf(16,24,32) && packet.remaining() >= 28)
        val nonce = ByteArray(12).also { packet.get(it) }
        val ciphertext = ByteArray(packet.remaining()).also { packet.get(it) }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        return readUtf8(cipher.doFinal(ciphertext).inputStream())
    }
}

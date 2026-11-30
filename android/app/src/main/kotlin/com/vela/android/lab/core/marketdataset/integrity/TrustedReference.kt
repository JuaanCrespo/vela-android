package com.vela.android.lab.core.marketdataset.integrity

import com.vela.android.lab.core.marketdataset.domain.*
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** A ledger generation and its chain head. Generation 0 is the empty dataset. */
data class ReferenceAnchor(val generation: Long, val head: MarketFingerprint) {
    init { require(generation >= 0) }
}

/**
 * An operation recorded before its database transaction and cleared only when its outcome is established. It states
 * exactly what that transaction would add, so a later process can tell whether it is stored.
 */
data class PendingOperation(
    val operationId: MarketFingerprint,
    val kind: OperationKind,
    /** The state the ledger has if the operation committed. */
    val target: ReferenceAnchor,
    val previousHead: MarketFingerprint,
    val contentDigest: MarketFingerprint,
    val sessionId: IngestSessionId?,
    /** The first receipt sequence of the operation; null when it adds no receipt. */
    val firstSequence: Long?,
    val sessionDigests: List<MarketFingerprint>,
    val receiptDigests: List<MarketFingerprint>,
    val revisionDigests: List<MarketFingerprint>,
    val eventDigests: List<MarketFingerprint>,
) {
    init {
        require(target.generation >= 1 && (firstSequence == null) == receiptDigests.isEmpty() &&
            (firstSequence == null || (firstSequence >= 0 && sessionId != null)))
        require(listOf(sessionDigests, receiptDigests, revisionDigests, eventDigests).all { it.size <= MAX_DIGESTS })
    }

    companion object {
        /** Bounds the reference record; one operation adds no more rows of one kind. */
        const val MAX_DIGESTS = 1_024
    }
}

/** Why nothing may be written until someone reviews the dataset, although no operation is pending. */
enum class ReviewReason {
    /** Processing failed closed, so a collector may have lost track of what it did. */
    PROCESSING_ABORTED,
    /** The reference or the ledger changed under its owner. */
    OWNERSHIP_VIOLATION,
    /** A check found the stored data differing from the trusted history. */
    INTEGRITY_VIOLATION,
}

data class ReviewRequirement(val reason: ReviewReason, val sessionId: IngestSessionId?)

/**
 * The trusted reference of one V2 dataset: the one record that says which stored history is the right one.
 *
 * Trust boundary. It is trusted to be changed only by the owning writer through the commit protocol, to be durable and
 * not to be restored to an earlier version together with the database. The database is not trusted at all. Who can
 * rewrite this record can make any database pass; nothing here prevents that without an authenticator whose key that
 * party does not hold, and nothing detects the reference and the database being restored together to an earlier pair.
 */
data class TrustedReference(
    val datasetId: DatasetId,
    val origin: DatasetOrigin,
    val schemaFingerprint: String,
    /** Counts the versions of this record. Every replacement adds one. */
    val revision: Long,
    /** Counts the owners that opened the dataset for writing. */
    val ownerEpoch: Long,
    val anchor: ReferenceAnchor,
    val pending: PendingOperation? = null,
    val review: ReviewRequirement? = null,
) {
    init {
        require(revision >= 1 && ownerEpoch >= 0 && FINGERPRINT.matches(schemaFingerprint))
        require(pending == null || (pending.target.generation == anchor.generation + 1 && pending.previousHead == anchor.head))
    }

    /** The next version of this record. */
    fun next(anchor: ReferenceAnchor = this.anchor, pending: PendingOperation? = this.pending,
        review: ReviewRequirement? = this.review, ownerEpoch: Long = this.ownerEpoch): TrustedReference =
        copy(revision = revision + 1, anchor = anchor, pending = pending, review = review, ownerEpoch = ownerEpoch)

    private companion object { val FINGERPRINT = Regex("[0-9a-f]{64}") }
}

/**
 * Deterministic text form, version trusted-reference-v1: fixed lines in fixed order, identifiers as the hexadecimal form
 * of their UTF-8 bytes. Decoding accepts exactly that form and nothing else.
 */
object TrustedReferenceCodec {
    const val HEADER = "VELA_TRUSTED_REFERENCE_V1"
    private const val NONE = "none"

    fun encode(reference: TrustedReference): String = buildString {
        fun line(key: String, value: String) { append(key).append('=').append(value).append('\n') }
        append(HEADER).append('\n')
        line("dataset", hex(reference.datasetId.value))
        line("origin", reference.origin.name)
        line("schema", reference.schemaFingerprint)
        line("revision", reference.revision.toString())
        line("owner", reference.ownerEpoch.toString())
        line("anchor", anchor(reference.anchor))
        val pending = reference.pending
        line("pending", if (pending == null) NONE else "present")
        if (pending != null) {
            line("pending.operation", pending.operationId.hex)
            line("pending.kind", pending.kind.name)
            line("pending.target", anchor(pending.target))
            line("pending.previous", pending.previousHead.hex)
            line("pending.content", pending.contentDigest.hex)
            line("pending.session", pending.sessionId?.let { hex(it.value) } ?: NONE)
            line("pending.first", pending.firstSequence?.toString() ?: NONE)
            line("pending.sessions", digests(pending.sessionDigests))
            line("pending.receipts", digests(pending.receiptDigests))
            line("pending.revisions", digests(pending.revisionDigests))
            line("pending.events", digests(pending.eventDigests))
        }
        line("review", reference.review?.let { "${it.reason.name}:${it.sessionId?.let { id -> hex(id.value) } ?: NONE}" } ?: NONE)
    }

    /** null: not exactly a record this version writes. */
    fun decode(text: String): TrustedReference? = try {
        val lines = text.split('\n')
        var at = 0
        fun raw(): String = lines[at++]
        fun value(key: String): String {
            val line = raw()
            require(line.startsWith("$key="))
            return line.substring(key.length + 1)
        }
        require(raw() == HEADER)
        val dataset = DatasetId(unhex(value("dataset")))
        val origin = DatasetOrigin.valueOf(value("origin"))
        val schema = value("schema")
        val revision = value("revision").toLong()
        val owner = value("owner").toLong()
        val anchor = anchorOf(value("anchor"))
        val pending = when (value("pending")) {
            NONE -> null
            "present" -> {
                val operation = MarketFingerprint(value("pending.operation"))
                val kind = OperationKind.valueOf(value("pending.kind"))
                val target = anchorOf(value("pending.target"))
                val previous = MarketFingerprint(value("pending.previous"))
                val content = MarketFingerprint(value("pending.content"))
                val session = value("pending.session").let { if (it == NONE) null else IngestSessionId(unhex(it)) }
                val first = value("pending.first").let { if (it == NONE) null else it.toLong() }
                PendingOperation(operation, kind, target, previous, content, session, first,
                    digestsOf(value("pending.sessions")), digestsOf(value("pending.receipts")),
                    digestsOf(value("pending.revisions")), digestsOf(value("pending.events")))
            }
            else -> throw IllegalArgumentException()
        }
        val review = value("review").let { stored ->
            if (stored == NONE) null else {
                val parts = stored.split(':')
                require(parts.size == 2)
                ReviewRequirement(ReviewReason.valueOf(parts[0]),
                    if (parts[1] == NONE) null else IngestSessionId(unhex(parts[1])))
            }
        }
        require(at == lines.size - 1 && lines.last().isEmpty())
        val decoded = TrustedReference(dataset, origin, schema, revision, owner, anchor, pending, review)
        // One record has one text, so anything else that happens to parse is refused.
        decoded.takeIf { encode(it) == text }
    } catch (_: IllegalArgumentException) { null }
    catch (_: IndexOutOfBoundsException) { null }

    private fun anchor(value: ReferenceAnchor) = "${value.generation}:${value.head.hex}"
    private fun anchorOf(text: String): ReferenceAnchor {
        val parts = text.split(':')
        require(parts.size == 2)
        return ReferenceAnchor(parts[0].toLong(), MarketFingerprint(parts[1]))
    }
    private fun digests(values: List<MarketFingerprint>) = if (values.isEmpty()) NONE else values.joinToString(",") { it.hex }
    private fun digestsOf(text: String): List<MarketFingerprint> =
        if (text == NONE) emptyList() else text.split(',').map(::MarketFingerprint)

    internal fun hex(value: String): String = value.toByteArray(Charsets.UTF_8)
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }

    private fun unhex(text: String): String {
        require(text.isNotEmpty() && text.length % 2 == 0)
        val bytes = ByteArray(text.length / 2) { index ->
            val high = Character.digit(text[index * 2], 16)
            val low = Character.digit(text[index * 2 + 1], 16)
            require(high >= 0 && low >= 0)
            (high * 16 + low).toByte()
        }
        return try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: CharacterCodingException) { throw IllegalArgumentException() }
    }
}

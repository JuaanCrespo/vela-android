package com.vela.android.lab.core.marketdataset.integrity

import com.vela.android.lab.core.marketdataset.domain.DatasetId
import com.vela.android.lab.core.marketdataset.domain.MarketFingerprint
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE

enum class ReferenceProblem { UNREADABLE, MALFORMED, CHECKSUM, AUTHENTICATION, OTHER_DATASET }

sealed class ReferenceLoad {
    /** No record exists. It is never created from what a database holds. */
    object Missing : ReferenceLoad() { override fun toString() = "Missing" }
    data class Loaded(val reference: TrustedReference) : ReferenceLoad()
    data class Unverifiable(val problem: ReferenceProblem) : ReferenceLoad()
}

/**
 * NOT_WRITTEN: the stored record is certainly unchanged. CONFLICT: the stored record was not the expected one.
 * UNKNOWN: which record is stored could not be established.
 */
enum class ReferenceWrite { WRITTEN, NOT_WRITTEN, CONFLICT, UNKNOWN }

/**
 * What protects the record. FILE_PERMISSIONS_ONLY: only the operating system's access control; whoever can write the
 * file can forge it. AUTHENTICATED: forging also needs the authenticator's key. Neither detects an earlier genuine
 * record restored together with the database it described.
 */
enum class ReferenceAssurance { FILE_PERMISSIONS_ONLY, AUTHENTICATED }

/** Read access, which is all a reader gets. */
interface TrustedReferenceSource {
    fun load(): ReferenceLoad
}

/** Write access, used only by the owner of the dataset. */
interface TrustedReferenceStore : TrustedReferenceSource {
    val assurance: ReferenceAssurance
    /** Stores the first record, only when none exists. */
    fun create(initial: TrustedReference): ReferenceWrite
    /** Replaces [expected] with its next version, atomically and durably, only when it is the stored record. */
    fun replace(expected: TrustedReference, next: TrustedReference): ReferenceWrite
}

/** A message authentication code over the record. No implementation and no key ships with the dataset. */
interface ReferenceAuthenticator {
    fun tag(content: ByteArray): String
    fun matches(content: ByteArray, tag: String): Boolean
}

/** Exclusive write ownership of one dataset. */
interface OwnershipLock {
    /** null: another owner holds it, or it cannot be acquired. Never waits. */
    fun tryAcquire(): AutoCloseable?
}

/**
 * The record in one file outside the database, replaced by writing a new file, forcing it to storage and renaming it over
 * the old one, so the stored record is always one complete version. A checksum detects damage; it authenticates nothing.
 *
 * Verified on a desktop file system only. Whether a rename survives power loss depends on the platform; the directory is
 * forced where the platform allows it.
 */
class FileTrustedReferenceStore(private val directory: Path, private val datasetId: DatasetId,
    private val authenticator: ReferenceAuthenticator? = null) : TrustedReferenceStore {
    private val name = "reference-" + MarketFingerprint.ofCanonical("trusted-reference-file:" + datasetId.value).hex
    internal val file: Path = directory.resolve("$name.vtr")
    private val staged: Path = directory.resolve("$name.next")
    /** Test hook between writing the new record and publishing it. */
    internal var beforePublish: (() -> Unit)? = null

    override val assurance: ReferenceAssurance =
        if (authenticator == null) ReferenceAssurance.FILE_PERMISSIONS_ONLY else ReferenceAssurance.AUTHENTICATED

    fun ownershipLock(): OwnershipLock = FileOwnershipLock(directory.resolve("$name.lock"))

    @Synchronized override fun load(): ReferenceLoad {
        val bytes = try {
            if (!Files.exists(file)) return ReferenceLoad.Missing
            if (Files.size(file) > MAX_BYTES) return ReferenceLoad.Unverifiable(ReferenceProblem.MALFORMED)
            Files.readAllBytes(file)
        } catch (_: IOException) { return ReferenceLoad.Unverifiable(ReferenceProblem.UNREADABLE) }
        return parse(bytes)
    }

    private fun parse(bytes: ByteArray): ReferenceLoad {
        fun bad(problem: ReferenceProblem) = ReferenceLoad.Unverifiable(problem)
        val text = String(bytes, Charsets.UTF_8)
        if (!text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) return bad(ReferenceProblem.MALFORMED)
        val at = text.indexOf("\nchecksum=")
        if (at < 0) return bad(ReferenceProblem.MALFORMED)
        val body = text.substring(0, at + 1)
        val trailer = text.substring(at + 1).split('\n')
        val checksum = trailer.first().removePrefix("checksum=")
        if (checksum != checksumOf(body)) return bad(ReferenceProblem.CHECKSUM)
        val tag = if (authenticator == null) {
            // A tag nothing here can check is not ignored: the record was written under another configuration.
            if (trailer.size != 2 || trailer[1].isNotEmpty()) return bad(ReferenceProblem.AUTHENTICATION)
            null
        } else {
            if (trailer.size != 3 || trailer[2].isNotEmpty() || !trailer[1].startsWith("tag=")) {
                return bad(ReferenceProblem.AUTHENTICATION)
            }
            trailer[1].removePrefix("tag=")
        }
        if (tag != null) {
            val matches = try { authenticator!!.matches(body.toByteArray(Charsets.UTF_8), tag) }
            catch (_: RuntimeException) { false }
            if (!matches) return bad(ReferenceProblem.AUTHENTICATION)
        }
        val reference = TrustedReferenceCodec.decode(body) ?: return bad(ReferenceProblem.MALFORMED)
        if (reference.datasetId != datasetId) return bad(ReferenceProblem.OTHER_DATASET)
        return ReferenceLoad.Loaded(reference)
    }

    @Synchronized override fun create(initial: TrustedReference): ReferenceWrite {
        require(initial.datasetId == datasetId)
        if (load() != ReferenceLoad.Missing) return ReferenceWrite.CONFLICT
        return publish(initial, ReferenceLoad.Missing)
    }

    @Synchronized override fun replace(expected: TrustedReference, next: TrustedReference): ReferenceWrite {
        require(next.datasetId == datasetId && next.revision == expected.revision + 1)
        val current = load()
        if (current != ReferenceLoad.Loaded(expected)) return ReferenceWrite.CONFLICT
        return publish(next, current)
    }

    private fun publish(next: TrustedReference, before: ReferenceLoad): ReferenceWrite {
        val body = TrustedReferenceCodec.encode(next)
        val content = buildString {
            append(body)
            append("checksum=").append(checksumOf(body)).append('\n')
            if (authenticator != null) append("tag=").append(authenticator.tag(body.toByteArray(Charsets.UTF_8))).append('\n')
        }.toByteArray(Charsets.UTF_8)
        if (content.size > MAX_BYTES) return ReferenceWrite.NOT_WRITTEN
        try {
            Files.createDirectories(directory)
            // The staged file is overwritten in place; a leftover from an interrupted write is never read.
            FileChannel.open(staged, CREATE, WRITE, TRUNCATE_EXISTING).use { channel ->
                val buffer = ByteBuffer.wrap(content)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
        } catch (_: IOException) { return ReferenceWrite.NOT_WRITTEN }
        beforePublish?.invoke()
        val failed = try { Files.move(staged, file, ATOMIC_MOVE, REPLACE_EXISTING); false } catch (_: IOException) { true }
        if (!failed) syncDirectory()
        return when (load()) {
            ReferenceLoad.Loaded(next) -> if (failed) ReferenceWrite.UNKNOWN else ReferenceWrite.WRITTEN
            before -> ReferenceWrite.NOT_WRITTEN
            else -> ReferenceWrite.UNKNOWN
        }
    }

    private fun syncDirectory() {
        // Not every platform lets a directory be opened; the record itself was already forced to storage.
        try { FileChannel.open(directory, READ).use { it.force(true) } } catch (_: IOException) { }
    }

    private fun checksumOf(body: String) = MarketFingerprint.ofCanonical(body).hex

    private companion object { const val MAX_BYTES = 524_288 }
}

/**
 * An operating system lock on one file, plus a process wide registry: the system lock excludes other processes, the
 * registry other instances of this process, whose second channel on the file must never be opened because closing it
 * could release the first lock. It excludes only writers that ask for it. Multi process exclusion has not been verified
 * on Android.
 */
class FileOwnershipLock(private val file: Path) : OwnershipLock {
    override fun tryAcquire(): AutoCloseable? {
        val key = file.toAbsolutePath().normalize().toString()
        synchronized(held) { if (!held.add(key)) return null }
        var channel: FileChannel? = null
        var lock: FileLock? = null
        try {
            file.parent?.let { Files.createDirectories(it) }
            channel = FileChannel.open(file, CREATE, WRITE)
            lock = channel.tryLock()
        } catch (_: IOException) {
        } catch (_: OverlappingFileLockException) {
        } finally {
            if (lock == null) {
                try { channel?.close() } catch (_: IOException) { }
                synchronized(held) { held.remove(key) }
            }
        }
        val acquired = lock ?: return null
        val owner = checkNotNull(channel)
        return object : AutoCloseable {
            private var closed = false
            @Synchronized override fun close() {
                if (closed) return
                closed = true
                try { acquired.release() } catch (_: IOException) { } finally {
                    try { owner.close() } catch (_: IOException) { }
                    synchronized(held) { held.remove(key) }
                }
            }
        }
    }

    private companion object { val held = HashSet<String>() }
}

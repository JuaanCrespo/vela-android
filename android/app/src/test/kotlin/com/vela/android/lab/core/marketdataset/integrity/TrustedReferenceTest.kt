package com.vela.android.lab.core.marketdataset.integrity

import com.vela.android.lab.core.marketdataset.domain.*
import com.vela.android.lab.core.marketdataset.ingestion.*
import java.nio.file.Files
import java.nio.file.Path
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/** 3.a.7: the trusted reference record, its file store and the ownership lock. Host file system only. */
class TrustedReferenceTest {
    @TempDir lateinit var temp: Path
    private val dataset = DatasetId("reference-tests")
    private fun fingerprint(value: String) = MarketFingerprint.ofCanonical(value)
    private fun initial(id: DatasetId = dataset) = TrustedReference(id, DatasetOrigin.NATIVE, fingerprint("schema").hex, 1, 0,
        ReferenceAnchor(0, fingerprint("genesis")))

    private fun pending(reference: TrustedReference) = PendingOperation(fingerprint("op"), OperationKind.EVIDENCE,
        ReferenceAnchor(reference.anchor.generation + 1, fingerprint("head")), reference.anchor.head, fingerprint("content"),
        IngestSessionId("sesión 😀;:=, x"), 7, emptyList(), listOf(fingerprint("a"), fingerprint("b")),
        listOf(fingerprint("c")), emptyList())

    @Test fun `every record round trips through its single text form`() {
        val plain = initial()
        val full = plain.next(pending = pending(plain),
            review = ReviewRequirement(ReviewReason.PROCESSING_ABORTED, IngestSessionId("A")))
        val unnamed = plain.next(review = ReviewRequirement(ReviewReason.OWNERSHIP_VIOLATION, null))
        for (reference in listOf(plain, full, unnamed)) {
            assertEquals(reference, TrustedReferenceCodec.decode(TrustedReferenceCodec.encode(reference)))
        }
    }

    @Test fun `no other text decodes`() {
        val text = TrustedReferenceCodec.encode(initial().let { it.next(pending = pending(it)) })
        val lines = text.split('\n')
        val variants = buildList {
            add(text.dropLast(1)); add(text + "\n"); add(text.replaceFirst("revision=2", "revision=02"))
            add(text.replaceFirst("owner=0", "owner= 0")); add(text.uppercase())
            for (index in lines.indices) if (lines[index].isNotEmpty()) {
                add(lines.filterIndexed { at, _ -> at != index }.joinToString("\n"))
                add(lines.mapIndexed { at, line -> if (at == index) "$line$line" else line }.joinToString("\n"))
            }
            add(text.replace("pending=present", "pending=none"))
            add(text.replace(Regex("anchor=0:"), "anchor=1:"))
        }
        for (variant in variants) assertNull(TrustedReferenceCodec.decode(variant), variant.take(80))
        println("V2_REFERENCE_CODEC refusedVariants=${variants.size}")
    }

    @Test fun `a pending operation can only follow the anchor it was built on`() {
        val reference = initial()
        val wrong = pending(reference).copy(previousHead = fingerprint("other"))
        assertThrows(IllegalArgumentException::class.java) { reference.next(pending = wrong) }
        val skipped = pending(reference).copy(target = ReferenceAnchor(2, fingerprint("head")))
        assertThrows(IllegalArgumentException::class.java) { reference.next(pending = skipped) }
    }

    @Test fun `the store replaces only the expected record, with the next version`() {
        val store = FileTrustedReferenceStore(temp.resolve("store"), dataset)
        assertEquals(ReferenceLoad.Missing, store.load())
        assertEquals(ReferenceAssurance.FILE_PERMISSIONS_ONLY, store.assurance)
        val first = initial()
        assertEquals(ReferenceWrite.WRITTEN, store.create(first))
        assertEquals(ReferenceWrite.CONFLICT, store.create(first))
        val second = first.next(ownerEpoch = 1)
        assertEquals(ReferenceWrite.WRITTEN, store.replace(first, second))
        assertEquals(ReferenceWrite.CONFLICT, store.replace(first, first.next(ownerEpoch = 9)), "stale expectation")
        assertEquals(ReferenceLoad.Loaded(second), store.load())
        assertThrows(IllegalArgumentException::class.java) { store.replace(second, second.copy(ownerEpoch = 3)) }
        assertThrows(IllegalArgumentException::class.java) { store.create(initial(DatasetId("other"))) }
        // Each dataset has its own record in the same directory.
        val other = FileTrustedReferenceStore(temp.resolve("store"), DatasetId("other"))
        assertEquals(ReferenceLoad.Missing, other.load())
        assertEquals(ReferenceWrite.WRITTEN, other.create(initial(DatasetId("other"))))
        Files.copy(other.file, store.file, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        assertEquals(ReferenceLoad.Unverifiable(ReferenceProblem.OTHER_DATASET), store.load())
    }

    @Test fun `an interrupted publication leaves the previous record and a leftover is never read`() {
        val store = FileTrustedReferenceStore(temp.resolve("interrupted"), dataset)
        val first = initial()
        store.create(first)
        store.beforePublish = { throw IllegalStateException("interrupted") }
        assertThrows(IllegalStateException::class.java) { store.replace(first, first.next(ownerEpoch = 1)) }
        store.beforePublish = null
        assertEquals(ReferenceLoad.Loaded(first), store.load())
        val reopened = FileTrustedReferenceStore(temp.resolve("interrupted"), dataset)
        assertEquals(ReferenceLoad.Loaded(first), reopened.load())
        assertEquals(ReferenceWrite.WRITTEN, reopened.replace(first, first.next(ownerEpoch = 2)))
    }

    @Test fun `damage is detected and a checksum alone is not authentication`() {
        val store = FileTrustedReferenceStore(temp.resolve("damage"), dataset)
        store.create(initial())
        val bytes = Files.readAllBytes(store.file)
        val text = String(bytes, Charsets.UTF_8)
        Files.write(store.file, text.replace("owner=0", "owner=5").toByteArray())
        assertEquals(ReferenceLoad.Unverifiable(ReferenceProblem.CHECKSUM), store.load())
        // Whoever can write the file can recompute the checksum: the forged record is accepted without a key.
        val body = text.substring(0, text.indexOf("\nchecksum=") + 1).replace("owner=0", "owner=5")
        Files.write(store.file, (body + "checksum=" + MarketFingerprint.ofCanonical(body).hex + "\n").toByteArray())
        assertEquals(5L, (store.load() as ReferenceLoad.Loaded).reference.ownerEpoch, "documented limit")
        Files.write(store.file, ByteArray(600_000))
        assertEquals(ReferenceLoad.Unverifiable(ReferenceProblem.MALFORMED), store.load())
    }

    /** A message authentication code with a key made for this test only. No key ships with the application. */
    private class TestAuthenticator(key: ByteArray) : ReferenceAuthenticator {
        private val spec = SecretKeySpec(key, "HmacSHA256")
        override fun tag(content: ByteArray): String = Mac.getInstance("HmacSHA256").run { init(spec); doFinal(content) }
            .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
        override fun matches(content: ByteArray, tag: String) = tag(content) == tag
    }

    @Test fun `with an authenticator a record forged without the key is refused`() {
        val random = java.security.SecureRandom()
        val key = ByteArray(32).also(random::nextBytes)
        val directory = temp.resolve("authenticated")
        val store = FileTrustedReferenceStore(directory, dataset, TestAuthenticator(key))
        assertEquals(ReferenceAssurance.AUTHENTICATED, store.assurance)
        val first = initial()
        assertEquals(ReferenceWrite.WRITTEN, store.create(first))
        val genuine = Files.readAllBytes(store.file)
        val text = String(genuine, Charsets.UTF_8)
        val body = text.substring(0, text.indexOf("\nchecksum=") + 1).replace("owner=0", "owner=5")
        val checksum = "checksum=" + MarketFingerprint.ofCanonical(body).hex + "\n"
        val tag = text.substringAfter("tag=")
        for (forged in listOf(body + checksum, body + checksum + "tag=" + tag, body + checksum + "tag=" + "0".repeat(64) + "\n")) {
            Files.write(store.file, forged.toByteArray())
            assertEquals(ReferenceLoad.Unverifiable(ReferenceProblem.AUTHENTICATION), store.load())
        }
        Files.write(store.file, genuine)
        assertEquals(ReferenceLoad.Loaded(first), store.load())
        val wrongKey = FileTrustedReferenceStore(directory, dataset, TestAuthenticator(ByteArray(32).also(random::nextBytes)))
        assertEquals(ReferenceLoad.Unverifiable(ReferenceProblem.AUTHENTICATION), wrongKey.load())
        // A store without the key does not accept a tagged record as if the tag were not there.
        assertEquals(ReferenceLoad.Unverifiable(ReferenceProblem.AUTHENTICATION),
            FileTrustedReferenceStore(directory, dataset).load())
        // A genuine earlier record still authenticates: the code does not detect rollback.
        assertEquals(ReferenceWrite.WRITTEN, store.replace(first, first.next(ownerEpoch = 1)))
        Files.write(store.file, genuine)
        assertEquals(ReferenceLoad.Loaded(first), store.load(), "documented limit")
    }

    @Test fun `ownership excludes a second holder in this process until released`() {
        val lock = FileTrustedReferenceStore(temp.resolve("lock"), dataset).ownershipLock()
        val first = lock.tryAcquire()
        assertNotNull(first)
        val second = FileTrustedReferenceStore(temp.resolve("lock"), dataset).ownershipLock()
        repeat(50) { assertNull(second.tryAcquire()) }
        first!!.close(); first.close()
        val third = second.tryAcquire()
        assertNotNull(third)
        assertNull(lock.tryAcquire())
        third!!.close()
    }
}

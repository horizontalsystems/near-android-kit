package io.horizontalsystems.nearkit

import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonParser
import io.horizontalsystems.nearkit.NearKit.SignError
import io.horizontalsystems.nearkit.crypto.Hashes
import io.horizontalsystems.nearkit.crypto.PublicKey
import io.horizontalsystems.nearkit.database.Storage
import io.horizontalsystems.nearkit.network.ConnectionManager
import io.horizontalsystems.nearkit.network.Network
import io.horizontalsystems.nearkit.sync.SyncTimer
import io.horizontalsystems.nearkit.sync.Syncer
import io.horizontalsystems.nearkit.sync.TransactionSyncer
import io.horizontalsystems.nearkit.transaction.Action
import io.horizontalsystems.nearkit.transaction.FtActions
import io.horizontalsystems.nearkit.transaction.ISigner
import io.horizontalsystems.nearkit.transaction.MessagePayload
import io.horizontalsystems.nearkit.transaction.SignedTransaction
import io.horizontalsystems.nearkit.transaction.Signer
import io.horizontalsystems.nearkit.transaction.Transaction
import io.horizontalsystems.nearkit.transaction.TransactionSender
import io.horizontalsystems.nearkit.transaction.TransactionSender.SendError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.math.ec.rfc8032.Ed25519
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.math.BigInteger
import java.util.Base64

/**
 * Signing through an injected [ISigner]: the signer gets exactly the hash NEAR signs, the kit
 * checks what comes back before anything is submitted, and the key-holding [Signer] takes the
 * same path. Ed25519 here is deterministic, so the two paths are compared byte for byte.
 */
@Suppress("DEPRECATION")
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ExternalSignerTest {

    private class SignerFailure : Exception()

    /** An [ISigner] whose answer the test chooses; records what it was asked to sign. */
    private class TestSigner(
        override val publicKey: ByteArray,
        private val handler: suspend (ByteArray) -> ByteArray,
    ) : ISigner {
        val messages = mutableListOf<ByteArray>()

        override suspend fun sign(message: ByteArray): ByteArray {
            messages += message.copyOf()
            return handler(message)
        }
    }

    private val near = FakeNear()
    private lateinit var storage: Storage
    private lateinit var sender: TransactionSender
    private lateinit var kit: NearKit
    private val reported = mutableListOf<String>()

    private val key = Ed25519PrivateKeyParameters(ByteArray(32) { 7 }, 0)
    private val otherKey = Ed25519PrivateKeyParameters(ByteArray(32) { 8 }, 0)
    private val publicKey = key.generatePublicKey().encoded
    private val legacySigner = Signer(ByteArray(32) { 7 })
    private val accountId = legacySigner.publicKey.implicitAccountId

    private val included = FakeNear.result("""{"final_execution_status":"INCLUDED"}""")
    private val transfer = listOf(Action.Transfer(BigInteger.TEN))

    private fun accessKey(nonce: Long = 41, fullAccess: Boolean = true): String {
        val permission = if (fullAccess) "\"FullAccess\"" else """{"FunctionCall":{"allowance":null,"receiver_id":"app.near","method_names":[]}}"""
        return FakeNear.result(
            """{"nonce":$nonce,"permission":$permission,"block_hash":"4vJ9JU1bJJE96FWSJKvHsmmFADCg4gpZQff4P3bkLKi","block_height":100}"""
        )
    }

    @Before
    fun setUp() {
        storage = FakeNear.storage()
        sender = TransactionSender(accountId, near.rpcProvider, storage) { reported += it.hash }
        kit = kit(signer = null)
    }

    @After
    fun noUnexpectedRequests() {
        assertEquals(emptyList<String>(), near.unexpected)
    }

    /** A kit on the fake nodes; [signer] is the key it holds, none for a watch-only kit. */
    private fun kit(signer: Signer?): NearKit {
        val transactionSyncer = TransactionSyncer(accountId, near.rpcProvider, near.fastNearProvider, storage)
        val syncer = Syncer(
            accountId, SyncTimer(15, ConnectionManager(ApplicationProvider.getApplicationContext())),
            near.rpcProvider, near.fastNearProvider, transactionSyncer, storage,
        )
        val kitSender = TransactionSender(accountId, near.rpcProvider, storage) { reported += it.hash }
        return NearKit(accountId, Network.MainNet, signer, syncer, transactionSyncer, kitSender, near.rpcProvider, storage)
    }

    private fun sign(key: Ed25519PrivateKeyParameters, message: ByteArray): ByteArray = Ed25519Signer().run {
        init(true, key)
        update(message, 0, message.size)
        generateSignature()
    }

    private fun honestSigner() = TestSigner(publicKey) { sign(key, it) }

    private fun signer(handler: suspend (ByteArray) -> ByteArray) = TestSigner(publicKey, handler)

    private fun verifies(signature: ByteArray, message: ByteArray) =
        Ed25519.verify(signature, 0, publicKey, 0, message, 0, message.size)

    private fun calls(method: String) = near.requests.filter { it.first == method }.map { it.second }

    private fun sentTransactions(): List<SignedTransaction> = calls("send_tx").map {
        val params = JsonParser.parseString(it).asJsonObject.getAsJsonObject("params")
        SignedTransaction.decode(Base64.getDecoder().decode(params["signed_tx_base64"].asString))
    }

    private inline fun <reified T : Throwable> assertThrows(noinline body: suspend () -> Any?): T {
        val error = try {
            runBlocking { body() }
            null
        } catch (e: Throwable) {
            e
        }
        if (error == null) fail("no error")
        assertTrue("unexpected $error", error is T)
        return error as T
    }

    private fun assertNothingSent() {
        assertEquals(emptyList<String>(), calls("send_tx"))
        assertEquals(emptyList<String>(), reported)
        assertEquals(0, storage.getPendingTransactions().size)
    }

    private fun transaction(publicKey: PublicKey = legacySigner.publicKey, signerId: String = accountId) =
        Transaction(signerId, publicKey, BigInteger.valueOf(9), "bob.near", ByteArray(32) { 3 }, transfer)

    private fun withoutSignature(signed: SignedTransaction) = signed.encode().dropLast(64)

    // ---- sending ----

    @Test
    fun signerGetsTheTransactionHashAndItsSignatureIsBroadcast() = runBlocking {
        near.answer("query", accessKey(nonce = 41))
        near.answer("send_tx", included)
        val signer = honestSigner()

        val transaction = sender.send(signer, "bob.near", transfer)

        val sent = sentTransactions().single()
        assertEquals(1, signer.messages.size)
        assertArrayEquals(sent.transaction.hash(), signer.messages[0])
        assertArrayEquals(Hashes.sha256(sent.transaction.encode()), signer.messages[0])
        assertArrayEquals(signer.publicKey, sent.transaction.publicKey.data)
        assertEquals(accountId, sent.transaction.signerId)
        assertEquals(BigInteger.valueOf(42), sent.transaction.nonce)
        assertTrue(verifies(sent.signature, sent.transaction.hash()))
        assertEquals(sent.hash, transaction.hash)
        val query = JsonParser.parseString(calls("query").single()).asJsonObject.getAsJsonObject("params")
        assertEquals(legacySigner.publicKey.toString(), query["public_key"].asString)
        assertEquals(listOf(sent.hash), reported)
    }

    @Test
    fun keySignerAndExternalSignerSendTheSameTransaction() = runBlocking {
        near.answer("query", accessKey(nonce = 41), accessKey(nonce = 41))
        near.answer("send_tx", included, included)
        val actions = FtActions.transfer("bob.near", BigInteger.valueOf(5), "hi", BigInteger("1250000000000000000000"))

        sender.send(legacySigner.keySigner, "usdt.tether-token.near", actions)
        sender.send(honestSigner(), "usdt.tether-token.near", actions)

        val sent = sentTransactions()
        assertEquals(2, sent.size)
        assertArrayEquals(sent[0].transaction.encode(), sent[1].transaction.encode())
        assertEquals(sent[0].hash, sent[1].hash)
        // the signature too: Ed25519 is deterministic
        assertArrayEquals(sent[0].encode(), sent[1].encode())
        assertTrue(verifies(sent[0].signature, sent[0].transaction.hash()))
        // and both are what the key signed before there was an ISigner
        assertArrayEquals(legacySigner.sign(sent[0].transaction).encode(), sent[1].encode())
    }

    @Test
    fun signatureOfAnotherKeyIsNotBroadcast() {
        near.answer("query", accessKey())

        assertThrows<SignError.InvalidSignature> {
            sender.send(signer { sign(otherKey, it) }, "bob.near", transfer)
        }
        assertNothingSent()
    }

    @Test
    fun signatureOverOtherBytesIsNotBroadcast() {
        near.answer("query", accessKey())

        assertThrows<SignError.InvalidSignature> {
            // signs the hash of the hash: a signer that hashes once more
            sender.send(signer { sign(key, Hashes.sha256(it)) }, "bob.near", transfer)
        }
        assertNothingSent()
    }

    @Test
    fun signatureOfWrongLengthIsNotBroadcast() {
        near.answer("query", accessKey(), accessKey(), accessKey())

        assertThrows<SignError.InvalidSignatureLength> {
            sender.send(signer { sign(key, it).copyOf(63) }, "bob.near", transfer)
        }
        assertThrows<SignError.InvalidSignatureLength> {
            sender.send(signer { sign(key, it) + 0 }, "bob.near", transfer)
        }
        assertThrows<SignError.InvalidSignatureLength> {
            sender.send(signer { ByteArray(0) }, "bob.near", transfer)
        }
        assertNothingSent()
    }

    @Test
    fun signerErrorIsRethrownUnchangedAndNothingIsBroadcast() {
        near.answer("query", accessKey(), accessKey())
        val failure = SignerFailure()
        val cancellation = CancellationException("user cancelled")

        assertSame(failure, assertThrows<SignerFailure> {
            sender.send(signer { throw failure }, "bob.near", transfer)
        })
        assertSame(cancellation, assertThrows<CancellationException> {
            sender.send(signer { throw cancellation }, "bob.near", transfer)
        })
        assertNothingSent()
    }

    /** The signer answers correctly, but its call was cancelled meanwhile: no broadcast. */
    @Test
    fun callCancelledWhileSigningIsNotBroadcast() {
        near.answer("query", accessKey())
        var finished = false

        runBlocking {
            val job = launch {
                sender.send(signer {
                    currentCoroutineContext()[Job]!!.cancel()
                    sign(key, it)
                }, "bob.near", transfer)
                finished = true
            }
            job.join()
            assertTrue(job.isCancelled)
        }
        assertTrue(!finished)
        assertNothingSent()
    }

    @Test
    fun publicKeyOfWrongSizeIsRefusedBeforeAnyRequest() {
        for (size in listOf(0, 31, 33)) {
            val signer = TestSigner(publicKey.copyOf(size)) { sign(key, it) }

            assertThrows<SignError.InvalidPublicKey> { sender.send(signer, "bob.near", transfer) }
            assertThrows<SignError.InvalidPublicKey> { kit.signTransaction(transaction(), signer) }
            assertEquals(0, signer.messages.size)
        }
        assertEquals(emptyList<Pair<String, String>>(), near.requests)
    }

    /** A key the account does not have: the node says so, and the signer is never asked. */
    @Test
    fun signerWhoseKeyIsNotOnTheAccountIsRefusedBeforeSigning() {
        val otherPublicKey = otherKey.generatePublicKey().encoded
        val signer = TestSigner(otherPublicKey) { sign(otherKey, it) }
        near.answer("query", FakeNear.error("UNKNOWN_ACCESS_KEY"), FakeNear.error("UNKNOWN_ACCESS_KEY"))

        assertThrows<TransactionSender.SendError.AccessKeyNotFound> { sender.send(signer, "bob.near", transfer) }
        assertThrows<TransactionSender.SendError.AccessKeyNotFound> { kit.signTransaction("bob.near", transfer, signer) }

        val lookups = calls("query")
        assertEquals(2, lookups.size)
        lookups.forEach { assertTrue(it, it.contains(PublicKey(otherPublicKey).toString())) }
        assertEquals(0, signer.messages.size)
        assertNothingSent()
    }

    /** The failed send must not hold the queue: the next one goes through. */
    @Test
    fun sendAfterRefusedSignatureStillWorks() {
        near.answer("query", accessKey(), accessKey())
        near.answer("send_tx", included)

        assertThrows<SignError.InvalidSignatureLength> {
            sender.send(signer { ByteArray(0) }, "bob.near", transfer)
        }
        runBlocking { sender.send(honestSigner(), "bob.near", transfer) }

        assertEquals(1, sentTransactions().size)
    }

    // ---- signing without sending ----

    @Test
    fun signTransactionWithFreshNonce() = runBlocking {
        near.answer("query", accessKey(nonce = 5), accessKey(nonce = 5))
        val signer = honestSigner()

        val signed = kit.signTransaction("bob.near", transfer, signer)
        val legacy = kit(legacySigner).signTransaction("bob.near", transfer)

        assertEquals(1, signer.messages.size)
        assertArrayEquals(signed.transaction.hash(), signer.messages[0])
        assertEquals(BigInteger.valueOf(6), signed.transaction.nonce)
        assertTrue(verifies(signed.signature, signed.transaction.hash()))
        assertArrayEquals(legacy.encode(), signed.encode())
        assertNothingSent()
    }

    @Test
    fun signGivenTransaction() = runBlocking {
        val transaction = transaction()
        val signer = honestSigner()

        val signed = kit.signTransaction(transaction, signer)
        val legacy = kit(legacySigner).signTransaction(transaction)

        assertEquals(1, signer.messages.size)
        assertArrayEquals(transaction.hash(), signer.messages[0])
        assertArrayEquals(transaction.encode(), signed.transaction.encode())
        assertTrue(verifies(signed.signature, transaction.hash()))
        assertArrayEquals(legacy.encode(), signed.encode())
    }

    @Test
    fun callerThatChangesItsTransactionWhileSigningGetsWhatWasSigned() = runBlocking {
        val args = "arguments".toByteArray()
        val blockHash = ByteArray(32) { 3 }
        val transaction = Transaction(
            accountId, legacySigner.publicKey, BigInteger.ONE, "bob.near", blockHash,
            listOf(Action.FunctionCall("method", args, BigInteger.ONE, BigInteger.ZERO)),
        )
        val encoded = transaction.encode()
        val hash = transaction.hash()
        // The caller's arrays change while the signer works
        val signer = signer { message ->
            sign(key, message).also {
                args.fill(0)
                blockHash.fill(0)
            }
        }

        val signed = kit.signTransaction(transaction, signer)

        assertArrayEquals(encoded, signed.transaction.encode())
        assertTrue(verifies(signed.signature, hash))
        assertTrue(verifies(signed.signature, signed.transaction.hash()))
    }

    @Test
    fun signerThatChangesItsAnswerAfterwardsDoesNotChangeTheSignature() = runBlocking {
        var answer = ByteArray(0)
        val signer = signer { message -> sign(key, message).also { answer = it } }

        val signed = kit.signTransaction(transaction(), signer)
        answer.fill(0)

        assertTrue(verifies(signed.signature, signed.transaction.hash()))
    }

    @Test
    fun signGivenTransactionRefusesForeignSignature() {
        val transaction = transaction()
        val failure = SignerFailure()

        assertThrows<SignError.InvalidSignature> {
            kit.signTransaction(transaction, signer { sign(otherKey, it) })
        }
        assertSame(failure, assertThrows<SignerFailure> {
            kit.signTransaction(transaction, signer { throw failure })
        })
    }

    /** A transaction of another key or account never reaches the signer. */
    @Test
    fun signGivenTransactionOfAnotherKeyOrAccountIsNotSigned() {
        val signer = honestSigner()
        val otherPublicKey = PublicKey(otherKey.generatePublicKey().encoded)

        assertThrows<SendError.SignerMismatch> {
            kit.signTransaction(transaction(publicKey = otherPublicKey), signer)
        }
        assertThrows<SendError.SignerMismatch> {
            kit.signTransaction(transaction(signerId = "mallory.near"), signer)
        }
        assertEquals(0, signer.messages.size)
    }

    // ---- NEP-413 messages ----

    @Test
    fun signMessageHandsOverThePayloadHash() = runBlocking {
        near.answer("query", accessKey())
        val payload = MessagePayload("hi", ByteArray(32) { 1 }, "app.near", "https://app.near/cb")
        val signer = honestSigner()

        val signed = kit.signMessage(payload, signer)
        val legacy = kit(legacySigner).signMessage(payload)

        assertEquals(1, signer.messages.size)
        assertArrayEquals(payload.hash(), signer.messages[0])
        assertEquals(accountId, signed.accountId)
        assertEquals(legacySigner.publicKey, signed.publicKey)
        assertTrue(verifies(signed.signature, payload.hash()))
        assertEquals(signed.accountId, legacy.accountId)
        assertEquals(signed.publicKey, legacy.publicKey)
        assertArrayEquals(legacy.signature, signed.signature)
        assertArrayEquals(legacySigner.sign(payload), signed.signature)
    }

    @Test
    fun signMessageRefusesBadSignatureAndPassesSignerError() {
        near.answer("query", accessKey(), accessKey(), accessKey(), accessKey())
        val payload = MessagePayload("hi", ByteArray(32) { 1 }, "app.near")
        val transaction = transaction()
        val cancellation = CancellationException("user cancelled")

        assertThrows<SignError.InvalidSignature> {
            kit.signMessage(payload, signer { sign(otherKey, it) })
        }
        // a valid signature of this key, but over a transaction instead of the message
        assertThrows<SignError.InvalidSignature> {
            kit.signMessage(payload, signer { sign(key, transaction.hash()) })
        }
        assertThrows<SignError.InvalidSignatureLength> {
            kit.signMessage(payload, signer { sign(key, it).copyOf(63) })
        }
        assertSame(cancellation, assertThrows<CancellationException> {
            kit.signMessage(payload, signer { throw cancellation })
        })
    }

    @Test
    fun signMessageNeedsFullAccessBeforeAskingTheSigner() {
        near.answer("query", accessKey(fullAccess = false))
        val payload = MessagePayload("hi", ByteArray(32) { 1 }, "app.near")
        val signer = honestSigner()

        assertThrows<SendError.NotFullAccessKey> { kit.signMessage(payload, signer) }
        assertEquals(0, signer.messages.size)
    }

    // ---- the signer cannot change what the kit checks ----

    /** The bytes handed over are a copy: a signer that overwrites them does not change what is verified. */
    @Test
    fun signerCannotAlterTheMessageItWasGiven() {
        val transaction = transaction()

        assertThrows<SignError.InvalidSignature> {
            kit.signTransaction(transaction, signer { message ->
                message.fill(0)
                sign(key, message)
            })
        }
    }

    // ---- a kit that holds a key ----

    @Test
    fun watchOnlyKitSignsOnlyWithAGivenSigner() {
        assertThrows<NearKit.WalletError.WatchOnly> { kit.sendNear("bob.near", BigInteger.TEN) }
        assertThrows<NearKit.WalletError.WatchOnly> { kit.signTransaction(transaction()) }
        assertThrows<NearKit.WalletError.WatchOnly> { kit.signMessage(MessagePayload("hi", ByteArray(32), "app.near")) }
        assertEquals(emptyList<Pair<String, String>>(), near.requests)
    }

    // ---- account id ----

    @Test
    fun addressFromPublicKey() {
        val vectors = JsonParser.parseString(javaClass.classLoader!!.getResource("near-js-vectors.json")!!.readText()).asJsonObject
        for (v in vectors.getAsJsonArray("keys").map { it.asJsonObject }) {
            val publicKey = PublicKey.fromString(v["publicKey"].asString)
            assertEquals(v["implicitAccount"].asString, Signer.address(publicKey.data))
        }
        assertEquals(accountId, Signer.address(honestSigner().publicKey))

        for (size in listOf(0, 31, 33, 64)) {
            try {
                Signer.address(ByteArray(size))
                fail("no error for $size bytes")
            } catch (e: SignError.InvalidPublicKey) {
                // expected
            }
        }
    }

    @Test
    fun publicKeyFromSeedMatchesTheKeyPath() {
        val seed = ByteArray(64) { it.toByte() }
        val signer = Signer.getInstance(seed)

        assertEquals(signer.publicKey, Signer.publicKey(seed))
        assertEquals(signer.publicKey, NearKit.publicKey(seed))
        assertEquals(signer.publicKey.implicitAccountId, Signer.address(Signer.publicKey(seed).data))
        assertEquals(signer.publicKey.implicitAccountId, NearKit.accountId(NearWallet.Seed(seed)))
    }
}

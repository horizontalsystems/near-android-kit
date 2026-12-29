package io.horizontalsystems.nearkit.transaction

import io.horizontalsystems.nearkit.NearKit.SignError
import io.horizontalsystems.nearkit.crypto.PublicKey
import io.horizontalsystems.nearkit.transaction.TransactionSender.SendError
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import org.bouncycastle.math.ec.rfc8032.Ed25519

/**
 * Signs for one Ed25519 key that the implementation holds; the kit never sees the key.
 *
 * The kit builds, serializes and hashes everything itself and hands over only the final bytes.
 * It does not trust the answer: a signature that is not 64 bytes, or that does not verify for
 * [publicKey] and the bytes it asked to sign, is refused with [SignError] before anything is
 * broadcast or returned. An exception the signer throws, `CancellationException` included,
 * reaches the caller unchanged, and nothing is broadcast or recorded.
 */
interface ISigner {
    /**
     * The raw 32-byte Ed25519 public key that is signed for, without the `ed25519:` prefix or
     * base58. [Signer.address] gives its implicit account id.
     */
    val publicKey: ByteArray

    /**
     * Signs [message] with pure Ed25519 (RFC 8032), exactly as given: no extra hashing, no prefix.
     *
     * [message] is always the 32 bytes NEAR signs:
     * - for a transaction, SHA-256 of its Borsh encoding ([Transaction.hash], also the
     *   transaction hash);
     * - for a NEP-413 message, SHA-256 of the Borsh encoding of the tagged payload
     *   ([MessagePayload.hash]).
     *
     * Returns the 64-byte signature `R ‖ S`.
     */
    suspend fun sign(message: ByteArray): ByteArray
}

/**
 * The one place a signature is asked for and checked, for the key-holding [Signer] and an
 * injected [ISigner] alike.
 */
internal object Signing {
    const val SIGNATURE_SIZE = 64

    fun publicKey(signer: ISigner): PublicKey {
        val data = signer.publicKey
        if (data.size != PublicKey.SIZE) throw SignError.InvalidPublicKey()
        // a copy: the signer cannot change the key after the kit has looked it up on the account
        return PublicKey(data.copyOf())
    }

    /** Throws unless [signature] is a 64-byte Ed25519 signature of [publicKey] over [message]. */
    fun verify(signature: ByteArray, message: ByteArray, publicKey: PublicKey) {
        if (signature.size != SIGNATURE_SIZE) throw SignError.InvalidSignatureLength()
        if (!Ed25519.verify(signature, 0, publicKey.data, 0, message, 0, message.size)) {
            throw SignError.InvalidSignature()
        }
    }

    /** Asks [signer] for a signature over [message] and returns it only if it verifies. */
    suspend fun signature(message: ByteArray, signer: ISigner, publicKey: PublicKey): ByteArray {
        // the signer gets its own copy: what is verified is what the kit asked to sign
        // and the kit keeps its own copy of the answer: what is returned is what was verified
        val signature = signer.sign(message.copyOf()).copyOf()
        // a call cancelled while the signer worked must not go on to broadcast
        currentCoroutineContext().ensureActive()
        verify(signature, message, publicKey)
        return signature
    }

    /** Signs the transaction's hash. The transaction must name the signer's key. */
    suspend fun sign(transaction: Transaction, signer: ISigner): SignedTransaction {
        // A snapshot, decoded from the encoding: the caller may change the arrays of its
        // transaction or actions while the signer works, and what is returned must be what was hashed
        val snapshot = Transaction.decode(transaction.encode())
        if (snapshot.publicKey != publicKey(signer)) throw SendError.SignerMismatch()
        return SignedTransaction(snapshot, signature(snapshot.hash(), signer, snapshot.publicKey))
    }
}

/**
 * The key-holding [Signer] behind [ISigner], so both ways of signing run the same code. Internal
 * on purpose: [Signer] itself must not offer to sign caller-chosen bytes.
 */
internal class KeySigner(private val keyParameters: Ed25519PrivateKeyParameters) : ISigner {
    override val publicKey: ByteArray get() = keyParameters.generatePublicKey().encoded

    fun signature(message: ByteArray): ByteArray {
        val signer = Ed25519Signer()
        signer.init(true, keyParameters)
        signer.update(message, 0, message.size)
        return signer.generateSignature()
    }

    override suspend fun sign(message: ByteArray): ByteArray = signature(message)
}

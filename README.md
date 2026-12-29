# near-android-kit

NEAR Protocol kit for Android, in the style of the other HorizontalSystems `*-kit-android`
libraries. It derives keys, syncs balance, tokens and history, and signs and submits
transactions without any third-party NEAR SDK.

## What it does

- **Keys.** Ed25519 at SLIP-10 `m/44'/397'/0'` from a BIP39 seed, the path near-seed-phrase
  (MyNearWallet, near-cli) and Trust Wallet use, so the same words give the same key everywhere.
  Ledger uses `44'/397'/0'/0'/1'`, a different key. `ed25519:…` secret keys import too.
- **Accounts.** The key's implicit account (64 hex characters) by default, or a named account
  (`alice.near`) the key controls. `NearKit.findAccounts` lists both, confirming each named
  account on chain.
- **Sync.** Latest block and gas price, `view_account`, token balances and history, polled over
  JSON-RPC with endpoint failover. The RPC has no per-account history or token list, so those
  come from the [FastNEAR](https://docs.fastnear.com) indexer.
- **Balance.** `availableBalance` is the balance minus storage staking. Accounts using up to
  770 bytes need none (NEP-448); above that the whole usage is staked at 10^19 yocto per byte.
- **Tokens.** NEP-141 balances, `ft_metadata`, and transfers that include the receiver's NEP-145
  storage deposit when it is not registered yet. The token contract sets that deposit, so it is
  capped at 0.1 NEAR, and `sendFt` refuses to send when it differs from the confirmed estimate.
  History reads NEP-297 events and the plain-text logs of older contracts such as wrap.near.
- **Sending.** Transactions are Borsh-encoded, and the SHA-256 hash is signed with Ed25519.
  They are submitted with `send_tx` and tracked from pending to final. A pending send that no
  node knows once its block hash expires is marked failed.
- **Fees.** Two numbers from the runtime config:
  - `fee` is what the send finally costs.
  - `requiredBalance` is what the account must hold up front. Gas is bought at no less than
    `min_gas_purchase_price` (10× the usual gas price) and partly refunded.
  - A transfer to an implicit account always pays account-creation gas, and one that creates
    the account also pays the 0.007 NEAR creation charge.

## Usage

```kotlin
val signer: ISigner = …   // holds the key, see "Signing" below
val accountId = Signer.address(signer.publicKey)                                 // the implicit account of the key
val accounts = NearKit.findAccounts(PublicKey(signer.publicKey), Network.MainNet) // implicit first, then named
val kit = NearKit.getInstance(context, NearWallet.WatchOnly(accounts.first()), Network.MainNet, walletId = "wallet-1")
kit.watchTokens(setOf("usdt.tether-token.near"))
kit.start()

kit.accountStateFlow.collect { state -> /* amount, available, storageUsage (yoctoNEAR) */ }
kit.ftBalancesFlow.collect { balances -> /* contractId, balance in the token's smallest unit */ }
kit.transactionsFlow.collect { changed -> /* new or updated Transaction records */ }

val estimate = kit.estimateNearTransfer(to)          // fee, requiredBalance
val max = kit.maxSendableNear(to)
val tx = kit.sendNear(to, NearAmount.toYocto(BigDecimal("1.5")), signer)
val ftEstimate = kit.estimateFtTransfer("usdt.tether-token.near", to, BigInteger("1000000"))
// show ftEstimate.storageDeposit to the user, then pass the confirmed estimate
val ftTx = kit.sendFt("usdt.tether-token.near", to, BigInteger("1000000"), estimate = ftEstimate, signer = signer)
```

## Signing

The kit never needs a seed or a private key. Everything that signs takes an `ISigner`, which the
app implements over wherever the key lives (keystore, hardware key):

```kotlin
interface ISigner {
    val publicKey: ByteArray                              // raw 32-byte Ed25519 key
    suspend fun sign(message: ByteArray): ByteArray       // 64-byte signature R ‖ S
}
```

`message` is always the 32 bytes NEAR signs: SHA-256 of the transaction's Borsh encoding
(`Transaction.hash()`), or for NEP-413 SHA-256 of the tagged payload (`MessagePayload.hash()`).
Sign it with pure Ed25519 as given, without hashing it again. The kit builds and hashes the
transaction itself.

```kotlin
class KeystoreSigner(override val publicKey: ByteArray) : ISigner {
    override suspend fun sign(message: ByteArray): ByteArray {
        // read the key, sign, forget the key
        val key = Ed25519PrivateKeyParameters(readKey(), 0)
        return Ed25519Signer().run { init(true, key); update(message, 0, message.size); generateSignature() }
    }
}
```

`sendNear`, `sendFt`, `sendTransaction`, both `signTransaction` and `signMessage` take an `ISigner`,
on any kit, a watch-only one included.

The kit does not trust the signer. Before anything is broadcast or returned it checks that
`publicKey` is 32 bytes, that the signature is 64 bytes and that it verifies for `publicKey` over
the bytes it asked to sign; otherwise it throws `NearKit.SignError` (`InvalidPublicKey`,
`InvalidSignatureLength`, `InvalidSignature`). An exception the signer throws,
`CancellationException` included, is rethrown unchanged, and nothing is broadcast or recorded as
pending. Sends of one kit run one at a time, so a signer that waits for the user holds back the
next send until it answers. `signTransaction(transaction, signer)` refuses a transaction that
names another account or another public key with `SendError.SignerMismatch`, without asking the
signer.

A kit made from `NearWallet.Seed` or `NearWallet.PrivateKey` holds the key, and its calls without a
signer (`sendNear(to, amount)` and the others) still work and take the same path, but are
deprecated, as are `Signer(privateKey)`, `Signer.getInstance(seed)` and `Signer.fromSecretKey`.
`Signer.publicKey(seed)` and `NearKit.publicKey(seed)` stay for restoring a wallet. On a kit made
from `NearWallet.WatchOnly("alice.near")` the calls without a signer throw
`NearKit.WalletError.WatchOnly`.

History per asset: `kit.getTransactions(token = NearKit.TOKEN_NATIVE)` or
`kit.getTransactions(token = "usdt.tether-token.near")`, paged by the timestamp and hash of the
last item. A `Transaction` carries the account's NEAR movements (`nearTransfers`,
`nearNetChange`) and token movements (`ftTransfers`) found anywhere in its receipt tree.

For dApps and swaps: `sendTransaction(receiverId, actions, signer)`, `signTransaction(..., signer)`,
`submit(signed)`, and `Transaction.decode` / `SignedTransaction.decode` for Borsh payloads a dApp
hands over. `signMessage(MessagePayload(...), signer)` signs NEP-413 messages (`near_signMessage`);
the kit never asks for a signature over bytes a dApp chose, since a dApp could pass a transaction
hash as the "message".

A send fails with `SendError.Rejected` only when no node knows the transaction. Any other error
may come after it reached the chain, so it stays in history as pending until it resolves or
expires; show it rather than offering to send again.

## Layout

| Package | Contents |
|---|---|
| `crypto` | Base58, account id rules, Ed25519 public key |
| `borsh` | Borsh writer and reader |
| `transaction` | Actions, `Transaction`/`SignedTransaction` codec, `Signer`, `FeeCalculator`, `FtActions`, `TransactionSender` |
| `network` | JSON-RPC provider with failover, FastNEAR client, connectivity |
| `sync` | Timer, account/token syncer, history syncer, receipt-tree converter |
| `database` | Room storage, one database per wallet id |

## Tests

```
./gradlew :nearkit:testDebugUnitTest
```

Offline tests check the kit against reference output:
- Keys against `near-seed-phrase`.
- Transaction bytes, hashes and signatures against `@near-js/transactions` 2.5.1.
- The converter against real mainnet and testnet transactions from FastNEAR and the RPC.

The live tests run with `NEARKIT_INTEGRATION=true`:
- **`MainnetReadTest`:** every RPC endpoint, the token list, history and account discovery.
- **`TestnetIntegrationTest`:** creates a funded account through the testnet helper, sends NEAR to
  a new implicit account, checks that a stale nonce is refused, then wraps NEAR and sends the
  token with a storage deposit. It then finds all of it in the index.
- **`NearKitRobolectricTest`:** the whole kit with Room and the sync timer: a watch-only mainnet
  sync, and a testnet send tracked from pending to final to indexed.

The `app` module is a sample. You can restore a mnemonic or secret key, pick an account, create a
funded `.testnet` account, send NEAR or a token, and see history.

## Not yet covered

NEP-413 message signing (WalletConnect `near_signMessage`), staking pools, NEP-245 multi-tokens
(NEAR Intents balances), NFTs, delegate actions (meta transactions), and Ledger's derivation path.

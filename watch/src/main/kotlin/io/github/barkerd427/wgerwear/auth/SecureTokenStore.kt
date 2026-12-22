package io.github.barkerd427.wgerwear.auth

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.DataStoreFactory
import androidx.datastore.core.Serializer
import androidx.datastore.dataStoreFile
import com.google.crypto.tink.Aead
import io.github.barkerd427.wgerwear.core.auth.TokenStore
import io.github.barkerd427.wgerwear.core.auth.Tokens
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first

/**
 * The token pair, encrypted with Tink AES-256-GCM. The AEAD keyset is itself wrapped by an Android
 * Keystore master key ([create]); the ciphertext is one DataStore file, so [save] replaces the pair
 * atomically (DataStore writes a temp file and renames it), which the rotation rule in `TokenManager`
 * relies on.
 *
 * A blob that cannot be decrypted with a working keyset (a corrupt file) loads as null, i.e. signed
 * out. The app is excluded from backups, so neither the keyset nor the tokens leave the watch.
 * The app opens it through [KeystoreTokenStore] ([create]), which handles Keystore failures.
 */
class SecureTokenStore(private val dataStore: DataStore<ByteArray>, private val aead: Aead) : TokenStore {

    override suspend fun load(): Tokens? {
        val blob = dataStore.data.first()
        if (blob.isEmpty()) return null
        return try {
            Tokens.decode(String(aead.decrypt(blob, AD), Charsets.UTF_8))
        } catch (_: Exception) {
            null // undecryptable or unreadable: signed out (no token is ever logged)
        }
    }

    override suspend fun save(t: Tokens) {
        val blob = aead.encrypt(t.encode().toByteArray(Charsets.UTF_8), AD)
        dataStore.updateData { blob }
    }

    override suspend fun clear() {
        dataStore.updateData { ByteArray(0) }
    }

    private object BlobSerializer : Serializer<ByteArray> {
        override val defaultValue: ByteArray = ByteArray(0)
        override suspend fun readFrom(input: InputStream): ByteArray = input.readBytes()
        override suspend fun writeTo(t: ByteArray, output: OutputStream) = output.write(t)
    }

    companion object {
        /** Associated data: binds the ciphertext to this purpose and format version. */
        private val AD = "wger-wear/tokens/v1".toByteArray()

        /** The app's store; tests pass their own name so they never touch the app's files. */
        const val DEFAULT_NAME = "wger_tokens"

        fun tokenFile(context: Context, name: String): File = context.dataStoreFile("$name.bin")

        /** One DataStore per file per process: the Graph creates exactly one. */
        fun dataStore(file: File, scope: CoroutineScope): DataStore<ByteArray> =
            DataStoreFactory.create(BlobSerializer, scope = scope, produceFile = { file })

        /** Forgets the store: keyset prefs, token file and Keystore alias (signed out, nothing readable left). */
        fun wipe(context: Context, name: String = DEFAULT_NAME) = AndroidKeystoreAccess(context, name).wipe()

        /**
         * The app's token store. Never throws and does no Keystore work here (the Graph constructor
         * may run on the main thread); the Keystore is opened on first use by [KeystoreTokenStore].
         */
        fun create(context: Context, scope: CoroutineScope, name: String = DEFAULT_NAME): TokenStore {
            val file = tokenFile(context, name)
            return KeystoreTokenStore(AndroidKeystoreAccess(context, name)) { dataStore(file, scope) }
        }
    }
}

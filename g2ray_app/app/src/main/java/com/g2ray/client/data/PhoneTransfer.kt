package com.g2ray.client.data

import com.g2ray.client.model.*
import com.g2ray.client.network.SyncBinding
import com.g2ray.client.network.WorkerUrlNormalizer
import com.g2ray.client.parser.VlessUriParser
import com.g2ray.client.vpn.VpnSettingsSnapshot
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

// Only portable state goes on the wire. Never deserialize a file into arbitrary preference keys.
internal class PortableSetup(
    val accounts: List<G2RayAccount>,
    val keys: List<G2RayApiKey>,
    val profiles: List<StoredG2RayProfile>,
    val selection: ActiveSelection,
    val worker: WorkerControlPlane?,
    val bindings: Map<String, SyncBinding>,
    val settings: VpnSettingsSnapshot
) {
    /**
     * The part for somebody else: these accounts with their configs, GitHub tokens and pairings. The shared Worker can
     * start the other Codespaces as well, and the settings name apps and websites of this phone, so both stay here.
     * @param chosen the first one is selected there, the second one is its standby
     */
    fun only(chosen: List<String>): PortableSetup {
        require(chosen.isNotEmpty() && chosen.distinct().size == chosen.size)
        val owners = chosen.map { id -> accounts.single { it.id == id } }
        val main = owners.first()
        return PortableSetup(
            accounts = owners.map {
                it.copy(workerBaseUrl = "", fallbackWorkerBaseUrl = null, workerCodespaceId = null,
                    lastWorkerMessage = null, isDefault = it === main,
                    wakeMode = if (it.wakeMode == CodespaceWakeMode.WORKER) CodespaceWakeMode.AUTO else it.wakeMode)
            },
            keys = keys.filter { it.accountId in chosen && it.kind == ApiKeyKind.GITHUB_TOKEN },
            profiles = profiles.filter { it.accountId in chosen },
            selection = ActiveSelection(main.id, main.lastSelectedProfileId
                ?: profiles.filter { it.accountId == main.id }.let { own -> own.firstOrNull { it.isDefault } ?: own.firstOrNull() }?.id, null),
            worker = null,
            bindings = bindings.filterKeys { it in chosen },
            settings = VpnSettingsSnapshot(standbyAccountId = chosen.getOrNull(1))
        ).also(PortableSetup::validate)
    }

    fun validate() {
        fun <T> index(items: List<T>, id: (T) -> String) = items.associateBy(id).also { map ->
            require(map.size == items.size && map.keys.none { it.isBlank() })
        }
        val owners = index(accounts) { it.id }
        val configs = index(profiles) { it.id }
        val tokens = index(keys) { it.id }
        require(accounts.isNotEmpty())
        accounts.forEach { account ->
            account.workerBaseUrls().forEach(WorkerUrlNormalizer::baseUrl)
            account.lastSelectedProfileId?.let { require(configs[it]?.accountId == account.id) }
        }
        worker?.workerBaseUrls()?.forEach(WorkerUrlNormalizer::baseUrl)
        keys.forEach { require(it.accountId in owners && it.encryptedValue.isNotBlank()) }
        profiles.forEach { row ->
            require(row.accountId in owners)
            val p = VlessUriParser.parse(row.rawUri).getOrThrow()
            // A backup from the old Android form decoder may have stored a space for a raw '+'.
            val pathMatches = row.path == p.path || ('+' in p.path &&
                row.path == android.net.Uri.parse(row.rawUri).getQueryParameter("path"))
            require(row.transport == p.transport && row.address == p.address && row.port == p.port &&
                row.sni == p.sni.orEmpty() && row.hostHeader == p.hostHeader.orEmpty() && pathMatches)
        }
        selection.accountId?.let { require(it in owners) }
        selection.profileId?.let { require(configs.getValue(it).accountId == selection.accountId) }
        selection.apiKeyId?.let { require(tokens.getValue(it).accountId == selection.accountId) }
        settings.standbyAccountId?.let { require(it in owners) }
        bindings.forEach { (id, binding) ->
            require(owners.getValue(id).codespaceName == binding.pair().space)
            require(binding.managedIds.distinct().size == binding.managedIds.size)
            binding.managedIds.forEach { require(configs.getValue(it).accountId == id) }
            binding.etag?.let { tag -> require(tag.matches(Regex("\"[a-f0-9]{64}\""))) }
        }
    }
}

internal object PhoneTransfer {
    private val header = "G2RAY-BACKUP-1\n".toByteArray()
    private const val NONCE_BYTES = 12
    private const val TAG_BITS = 128
    private const val LIMIT = 4 * 1024 * 1024
    private const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val CODE_LENGTH = 32
    private val random = SecureRandom()
    private val adapter by lazy {
        Moshi.Builder().add(KotlinJsonAdapterFactory()).build()
            .adapter(PortableSetup::class.java).failOnUnknown()
    }

    // 160 random bits, not a user password. Grouping and case do not affect the key.
    private fun cipher(mode: Int, code: String, nonce: ByteArray): Cipher {
        val normalized = code.filterNot { it.isWhitespace() || it == '-' }.uppercase(Locale.ROOT)
        require(normalized.length == CODE_LENGTH && normalized.all { it in ALPHABET })
        val key = MessageDigest.getInstance("SHA-256").digest(normalized.toByteArray())
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BITS, nonce))
                updateAAD(header)
            }
        } finally {
            key.fill(0)
        }
    }

    fun write(setup: PortableSetup, output: OutputStream): String {
        setup.validate()
        val code = List(CODE_LENGTH) { ALPHABET[random.nextInt(ALPHABET.length)] }
            .chunked(4).joinToString("-") { it.joinToString("") }
        val nonce = ByteArray(NONCE_BYTES).also(random::nextBytes)
        val data = adapter.toJson(setup).toByteArray()
        try {
            require(data.size <= LIMIT)
            val encrypted = cipher(Cipher.ENCRYPT_MODE, code, nonce).doFinal(data)
            output.write(header)
            output.write(nonce)
            output.write(encrypted)
            output.flush()
        } finally {
            data.fill(0)
        }
        return code
    }

    fun read(input: InputStream, code: String): PortableSetup {
        val maxBytes = LIMIT + header.size + NONCE_BYTES + TAG_BITS / 8
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val count = input.read(chunk)
            if (count < 0) break
            require(count > 0 && buffer.size() + count <= maxBytes)
            buffer.write(chunk, 0, count)
        }
        val bytes = buffer.toByteArray()
        val start = header.size + NONCE_BYTES
        require(bytes.size > start + TAG_BITS / 8 && bytes.copyOf(header.size).contentEquals(header))
        val data = cipher(Cipher.DECRYPT_MODE, code, bytes.copyOfRange(header.size, start))
            .doFinal(bytes, start, bytes.size - start)
        return try {
            requireNotNull(adapter.fromJson(data.decodeToString(throwOnInvalidSequence = true)))
                .also(PortableSetup::validate)
        } finally {
            data.fill(0)
        }
    }
}

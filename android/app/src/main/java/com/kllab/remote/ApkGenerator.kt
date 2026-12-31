package com.kllab.remote

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.android.apksig.ApkSigner
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.CRC32

/**
 * Monta o APK do agente:
 *  1. lê o template embutido nos assets;
 *  2. sobrescreve o bloco fixo de assets/kl_config.json com servidor e token
 *     e corrige o CRC-32 do ZIP no cabeçalho local e no diretório central;
 *  3. assina (v2) com a chave fixa do laboratório;
 *  4. salva em Downloads.
 *
 * O bloco de config tem tamanho fixo de 512 bytes e é gravado sem compressão
 * no APK, então o patch é in-place e não mexe no alinhamento das entradas.
 */
object ApkGenerator {

    const val APK_MIME = "application/vnd.android.package-archive"

    private const val TEMPLATE_ASSET = "agent_template.apk"
    private const val KEYSTORE_ASSET = "kl_signing.p12"
    private const val KEY_ALIAS = "kl"
    private const val STORE_PASS = "kllab2026"
    private const val CONFIG_MAGIC = "KL-CFG-V1-"
    private const val CONFIG_BLOCK = 512
    private const val CONFIG_ENTRY = "assets/kl_config.json"
    private const val SIGNER_NAME = "KL"

    private const val SIG_LOCAL = 0x04034b50
    private const val SIG_CENTRAL = 0x02014b50
    private const val SIG_EOCD = 0x06054b50

    data class Result(val uri: Uri, val name: String)

    fun generate(context: Context, server: String, token: String): Result {
        require(server.isNotEmpty()) { "servidor vazio" }

        val template = context.assets.open(TEMPLATE_ASSET).use { it.readBytes() }
        patchConfig(template, server, token)

        val cache = context.cacheDir
        val patched = File(cache, "kl_patched.apk").apply { writeBytes(template) }
        val outName = "kl-remote-agent-${
            SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        }.apk"
        val signed = File(cache, outName)

        try {
            val keyStore = KeyStore.getInstance("PKCS12").apply {
                context.assets.open(KEYSTORE_ASSET).use { load(it, STORE_PASS.toCharArray()) }
            }
            val key = keyStore.getKey(KEY_ALIAS, STORE_PASS.toCharArray()) as PrivateKey
            val cert = keyStore.getCertificate(KEY_ALIAS) as X509Certificate
            val signer = ApkSigner.SignerConfig.Builder(SIGNER_NAME, key, listOf(cert)).build()
            ApkSigner.Builder(listOf(signer))
                .setInputApk(patched)
                .setOutputApk(signed)
                .setV1SigningEnabled(false)
                .setV2SigningEnabled(true)
                .setV3SigningEnabled(false)
                .build()
                .sign()

            return saveToDownloads(context, signed, outName)
        } finally {
            patched.delete()
            signed.delete()
        }
    }

    /**
     * Localiza assets/kl_config.json pelo diretório central do ZIP, grava o
     * bloco novo de 512 bytes e atualiza o CRC-32 nos dois cabeçalhos.
     */
    private fun patchConfig(bytes: ByteArray, server: String, token: String) {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val size = bytes.size

        var eocd = -1
        val minEocd = maxOf(0, size - 22 - 0xFFFF)
        var i = size - 22
        while (i >= minEocd) {
            if (buf.getInt(i) == SIG_EOCD) {
                eocd = i
                break
            }
            i--
        }
        require(eocd >= 0) { "template inválido: EOCD ausente" }

        val totalEntries = buf.getShort(eocd + 10).toInt() and 0xFFFF
        var pos = buf.getInt(eocd + 16)
        var localOffset = -1
        var centralOffset = -1

        for (n in 0 until totalEntries) {
            require(pos >= 0 && pos + 46 <= size) { "template inválido: diretório central" }
            require(buf.getInt(pos) == SIG_CENTRAL) { "template inválido: entrada central" }
            val method = buf.getShort(pos + 10).toInt() and 0xFFFF
            val compSize = buf.getInt(pos + 20)
            val nameLen = buf.getShort(pos + 28).toInt() and 0xFFFF
            val extraLen = buf.getShort(pos + 30).toInt() and 0xFFFF
            val commentLen = buf.getShort(pos + 32).toInt() and 0xFFFF
            val name = String(bytes, pos + 46, nameLen, Charsets.UTF_8)
            if (name == CONFIG_ENTRY) {
                require(method == 0) { "kl_config.json comprimido no template (noCompress quebrou)" }
                require(compSize == CONFIG_BLOCK) { "bloco de config com tamanho inesperado: $compSize" }
                centralOffset = pos
                localOffset = buf.getInt(pos + 42)
                break
            }
            pos += 46 + nameLen + extraLen + commentLen
        }
        require(localOffset >= 0 && centralOffset >= 0) { "template sem $CONFIG_ENTRY" }
        require(localOffset + 30 <= size && buf.getInt(localOffset) == SIG_LOCAL) { "cabeçalho local inválido" }

        val lNameLen = buf.getShort(localOffset + 26).toInt() and 0xFFFF
        val lExtraLen = buf.getShort(localOffset + 28).toInt() and 0xFFFF
        val dataOffset = localOffset + 30 + lNameLen + lExtraLen
        require(dataOffset + CONFIG_BLOCK <= size) { "bloco de config truncado" }

        val json = JSONObject()
            .put("server", server)
            .put("token", token)
            .toString()
        val content = CONFIG_MAGIC.toByteArray(Charsets.US_ASCII) + json.toByteArray(Charsets.UTF_8)
        require(content.size <= CONFIG_BLOCK) { "servidor ou token grande demais" }

        val block = ByteArray(CONFIG_BLOCK) { ' '.code.toByte() }
        content.copyInto(block, 0, 0, content.size)
        block.copyInto(bytes, dataOffset, 0, CONFIG_BLOCK)

        val crc = CRC32().apply { update(block) }.value.toInt()
        buf.putInt(localOffset + 14, crc)
        buf.putInt(centralOffset + 16, crc)
    }

    private fun saveToDownloads(context: Context, signed: File, name: String): Result {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, APK_MIME)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore recusou o arquivo")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                signed.inputStream().use { it.copyTo(out) }
            } ?: throw IllegalStateException("não abri o destino em Downloads")
            val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
        return Result(uri, name)
    }
}

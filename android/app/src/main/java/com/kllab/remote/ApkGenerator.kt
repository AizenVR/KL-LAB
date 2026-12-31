package com.kllab.remote

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.android.apksig.ApkSigner
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Monta o APK do agente:
 *  1. lê o template embutido nos assets;
 *  2. sobrescreve o bloco fixo kl_config.json com servidor e token;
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
    private const val SIGNER_NAME = "KL"

    data class Result(val uri: Uri, val name: String)

    fun generate(context: Context, server: String, token: String): Result {
        require(server.isNotEmpty()) { "servidor vazio" }

        val template = context.assets.open(TEMPLATE_ASSET).use { it.readBytes() }
        val offset = findConfigOffset(template)
        patchConfig(template, offset, server, token)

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

    private fun findConfigOffset(bytes: ByteArray): Int {
        // O DEX do agente contém a string CONFIG_MAGIC isolada; o bloco real é
        // seguido imediatamente do início do JSON do bloco de configuração.
        val marker = (CONFIG_MAGIC + "{\"").toByteArray(Charsets.US_ASCII)
        var found = -1
        var i = 0
        while (i <= bytes.size - marker.size) {
            var match = true
            for (j in marker.indices) {
                if (bytes[i + j] != marker[j]) {
                    match = false
                    break
                }
            }
            if (match) {
                if (found >= 0) throw IllegalStateException("template com marcador duplicado")
                found = i
                i += marker.size
            } else {
                i++
            }
        }
        if (found < 0) throw IllegalStateException("template sem marcador de configuração")
        if (found + CONFIG_BLOCK > bytes.size) throw IllegalStateException("bloco de config truncado")
        return found
    }

    private fun patchConfig(bytes: ByteArray, offset: Int, server: String, token: String) {
        val json = JSONObject()
            .put("server", server)
            .put("token", token)
            .toString()
        val content = CONFIG_MAGIC.toByteArray(Charsets.US_ASCII) + json.toByteArray(Charsets.UTF_8)
        if (content.size > CONFIG_BLOCK) {
            throw IllegalArgumentException("servidor ou token grande demais")
        }
        val block = ByteArray(CONFIG_BLOCK) { ' '.code.toByte() }
        content.copyInto(block, 0, 0, content.size)
        block.copyInto(bytes, offset, 0, CONFIG_BLOCK)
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

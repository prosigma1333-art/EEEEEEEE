package com.blud.cloner

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.android.apksig.ApkSigner
import java.io.File
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

object Cloner {
    private const val KEY = "cloner-key"
    private val OLD_SIGNATURE = Regex("""META-INF/([^/]+\.(SF|RSA|DSA|EC)|MANIFEST\.MF)""")

    /** apks[0] must be the base APK; the rest are its splits. */
    fun clone(
        context: Context,
        apks: List<File>,
        newPackage: String,
        label: String?,
        progress: (String) -> Unit,
    ): List<File> {
        val base = AxmlPatcher(read(apks[0], "AndroidManifest.xml"))
        val oldPackage = base.packageName
        require(newPackage != oldPackage) { "The new package name must be different" }
        val permissions = base.declaredPermissions()

        val work = File(context.cacheDir, "work")
        work.deleteRecursively()
        work.mkdirs()

        return apks.mapIndexed { i, apk ->
            progress("Rewriting part ${i + 1} of ${apks.size}…")
            val unsigned = File(work, "unsigned$i.apk")
            rewrite(apk, unsigned, oldPackage, newPackage, label, permissions)
            progress("Signing part ${i + 1} of ${apks.size}…")
            val signed = File(work, "clone$i.apk")
            sign(unsigned, signed)
            unsigned.delete()
            signed
        }
    }

    private fun read(apk: File, name: String): ByteArray = ZipFile(apk).use { zip ->
        val entry = zip.getEntry(name) ?: error("$name is missing. Is this really an APK?")
        zip.getInputStream(entry).use { it.readBytes() }
    }

    private fun rewrite(
        input: File,
        output: File,
        oldPackage: String,
        newPackage: String,
        label: String?,
        permissions: Set<String>,
    ) {
        ZipFile(input).use { zip ->
            ZipOutputStream(output.outputStream().buffered()).use { out ->
                val seen = HashSet<String>()
                for (entry in zip.entries()) {
                    if (entry.isDirectory || OLD_SIGNATURE.matches(entry.name)) continue
                    if (!seen.add(entry.name)) continue

                    val changed: ByteArray? = when (entry.name) {
                        "AndroidManifest.xml" ->
                            AxmlPatcher(zip.getInputStream(entry).use { it.readBytes() })
                                .patch(newPackage, label, permissions)
                        "resources.arsc" ->
                            AxmlPatcher.patchResources(
                                zip.getInputStream(entry).use { it.readBytes() },
                                oldPackage,
                                newPackage,
                            )
                        else -> null
                    }

                    val copy = ZipEntry(entry.name)
                    copy.time = entry.time
                    // Uncompressed files (native libs, resources.arsc) must stay uncompressed.
                    if (entry.method == ZipEntry.STORED) {
                        copy.method = ZipEntry.STORED
                        if (changed == null) {
                            copy.size = entry.size
                            copy.compressedSize = entry.size
                            copy.crc = entry.crc
                        } else {
                            copy.size = changed.size.toLong()
                            copy.compressedSize = changed.size.toLong()
                            copy.crc = CRC32().apply { update(changed) }.value
                        }
                    }
                    out.putNextEntry(copy)
                    if (changed != null) out.write(changed)
                    else zip.getInputStream(entry).use { it.copyTo(out) }
                    out.closeEntry()
                }
            }
        }
    }

    private fun sign(input: File, output: File) {
        val (key, cert) = signingKey()
        val signer = ApkSigner.SignerConfig.Builder("cloner", key, listOf(cert)).build()
        ApkSigner.Builder(listOf(signer))
            .setInputApk(input)
            .setOutputApk(output)
            .setMinSdkVersion(26)
            .setV1SigningEnabled(false)
            .setV2SigningEnabled(true)
            .setV3SigningEnabled(true)
            .build()
            .sign()
    }

    /** One key per install of this app, kept in the phone's secure keystore. */
    private fun signingKey(): Pair<PrivateKey, X509Certificate> {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(KEY)) {
            val spec = KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_SIGN)
                .setKeySize(2048)
                .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA512)
                .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1)
                .build()
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore")
                .apply { initialize(spec) }
                .generateKeyPair()
        }
        return Pair(
            store.getKey(KEY, null) as PrivateKey,
            store.getCertificate(KEY) as X509Certificate,
        )
    }
}

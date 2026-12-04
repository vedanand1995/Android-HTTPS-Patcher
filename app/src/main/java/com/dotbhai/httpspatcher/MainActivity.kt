package com.dotbhai.httpspatcher

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.dotbhai.httpspatcher.databinding.ActivityMainBinding
import brut.androlib.ApkDecoder
import brut.androlib.ApkBuilder
import brut.androlib.Config
import com.android.apksig.ApkSigner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.math.BigInteger
import java.util.Date
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var apkUri: Uri? = null
    private var certUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val apkPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                apkUri = result.data?.data
                log("APK Selected: ${apkUri?.lastPathSegment}")
            }
        }

        val certPicker = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            if (result.resultCode == Activity.RESULT_OK) {
                certUri = result.data?.data
                log("Cert Selected: ${certUri?.lastPathSegment}")
            }
        }

        binding.btnSelectApk.setOnClickListener {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply { type = "application/vnd.android.package-archive" }
            apkPicker.launch(intent)
        }

        binding.btnSelectCert.setOnClickListener {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply { type = "*/*" }
            certPicker.launch(intent)
        }

        binding.btnPatch.setOnClickListener {
            if (apkUri == null || certUri == null) {
                log("Error: Select both APK and Cert first!")
                return@setOnClickListener
            }
            binding.progressBar.visibility = View.VISIBLE
            binding.btnPatch.isEnabled = false
            startPatching()
        }
    }

    private fun startPatching() {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val workDir = File(cacheDir, "patch_work")
                if (workDir.exists()) workDir.deleteRecursively()
                workDir.mkdirs()

                val apkFile = File(workDir, "target.apk")
                val certFile = File(workDir, "cert.pem")
                
                copyUriToFile(apkUri!!, apkFile)
                copyUriToFile(certUri!!, certFile)
                log("Files copied to cache.")

                // 1. DECOMPILE
                log("Decompiling APK...")
                val config = Config.getDefaultConfig().apply {
                    isForced = true
                    isFrame = false
                    useAapt2 = true
                }
                val decoder = ApkDecoder(config)
                val decodedDir = File(workDir, "decoded")
                decoder.decode(apkFile, decodedDir)
                log("Decompiled successfully.")

                // 2. PATCH MANIFEST
                val manifest = File(decodedDir, "AndroidManifest.xml")
                var text = manifest.readText()
                if (!text.contains("networkSecurityConfig")) {
                    text = text.replace("<application ", "<application android:networkSecurityConfig=\"@xml/network_security_config\" ")
                    manifest.writeText(text)
                    log("Manifest patched.")
                }

                // 3. CREATE SECURITY CONFIG
                val xmlDir = File(decodedDir, "res/xml").apply { mkdirs() }
                File(xmlDir, "network_security_config.xml").writeText("""
                    <?xml version="1.0" encoding="utf-8"?>
                    <network-security-config>
                        <base-config cleartextTrafficPermitted="true">
                            <trust-anchors>
                                <certificates src="system" />
                                <certificates src="user" />
                                <certificates src="@raw/user_cert" />
                            </trust-anchors>
                        </base-config>
                    </network-security-config>
                """.trimIndent())
                
                // 4. INJECT CERT
                val rawDir = File(decodedDir, "res/raw").apply { mkdirs() }
                certFile.copyTo(File(rawDir, "user_cert.pem"))
                log("Certificate injected.")

                // 5. REBUILD
                log("Rebuilding APK...")
                val unaligned = File(workDir, "unpatched.apk")
                val builder = ApkBuilder(decodedDir, config)
                builder.build(unaligned)
                log("Rebuild complete.")

                // 6. SIGN APK
                log("Signing APK...")
                val finalApk = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "patched_${System.currentTimeMillis()}.apk")
                signApk(unaligned, finalApk)
                
                log("SUCCESS! Saved to Downloads: ${finalApk.name}")
                
                withContext(Dispatchers.Main) {
                    binding.progressBar.visibility = View.GONE
                    binding.btnPatch.isEnabled = true
                }

            } catch (e: Exception) {
                log("ERROR: ${e.message}")
                withContext(Dispatchers.Main) {
                    binding.progressBar.visibility = View.GONE
                    binding.btnPatch.isEnabled = true
                }
            }
        }
    }

    private fun signApk(input: File, output: File) {
        // Generate Self-Signed Cert in memory for signing
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048)
        val kp = kpg.generateKeyPair()
        
        val now = System.currentTimeMillis()
        val startDate = Date(now - 86400000L)
        val endDate = Date(now + 31536000000L)
        val name = X500Name("CN=Android Debug,O=Android,C=US")

        val certBuilder = JcaX509v3CertificateBuilder(
            name, BigInteger.valueOf(now), startDate, endDate, name, kp.publicKey
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA").build(kp.private)
        val cert = JcaX509CertificateConverter().getCertificate(certBuilder.build(signer))

        val signerConfig = ApkSigner.SignerConfig.Builder(
            "CERT", kp.private, listOf(cert)
        ).build()

        val apkSigner = ApkSigner.Builder(listOf(signerConfig))
            .setInputApk(input)
            .setOutputApk(output)
            .setV1SigningEnabled(true)
            .setV2SigningEnabled(true)
            .build()

        apkSigner.sign()
    }

    private fun copyUriToFile(uri: Uri, dest: File) {
        contentResolver.openInputStream(uri)?.use { input ->
            FileOutputStream(dest).use { output ->
                input.copyTo(output)
            }
        }
    }

    private fun log(msg: String) {
        runOnUiThread {
            binding.tvLog.append("$msg\n")
        }
    }
}

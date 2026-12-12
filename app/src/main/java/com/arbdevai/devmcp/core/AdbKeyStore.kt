package com.arbdevai.devmcp.core

import android.content.Context
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.security.Security
import java.security.cert.Certificate
import java.security.cert.CertificateFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Date
import org.spongycastle.asn1.x500.X500Name
import org.spongycastle.cert.jcajce.JcaX509CertificateConverter
import org.spongycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.spongycastle.jce.provider.BouncyCastleProvider
import org.spongycastle.operator.jcajce.JcaContentSignerBuilder

/**
 * RSA 2048 keypair + sertifikat X.509 self-signed untuk autentikasi
 * ADB wireless ke HP lain (v0.4.0). Pendekatan sama persis DrxTool
 * yang pairing-nya terbukti di Android 14: SpongyCastle untuk
 * sertifikat (BouncyCastle platform Android dipangkas dan bisa
 * NoClassDefFoundError), kunci hanya di file privat filesDir/adb,
 * tidak pernah masuk log atau keluar perangkat.
 */
object AdbKeyStore {
    private const val DIR = "adb"
    private const val KEY_FILE = "adbkey.pkcs8"
    private const val CERT_FILE = "adbkey.crt"

    @Synchronized
    fun getOrCreate(context: Context): KeyPair {
        ensureProvider()
        val dir = File(context.filesDir, DIR).apply { mkdirs() }
        val keyFile = File(dir, KEY_FILE)
        val certFile = File(dir, CERT_FILE)
        if (keyFile.exists() && certFile.exists()) {
            try {
                val keyFactory = KeyFactory.getInstance("RSA")
                val privateKey = keyFactory.generatePrivate(
                    PKCS8EncodedKeySpec(keyFile.readBytes())
                )
                val cert = CertificateFactory.getInstance("X.509")
                    .generateCertificate(certFile.inputStream())
                return KeyPair(cert.publicKey, privateKey)
            } catch (_: Exception) {
                keyFile.delete()
                certFile.delete()
            }
        }
        val keyPair = generate()
        keyFile.writeBytes(keyPair.private.encoded)
        val cert = generateCertificate(keyPair)
        certFile.writeBytes(cert.encoded)
        return KeyPair(cert.publicKey, keyPair.private)
    }

    @Synchronized
    fun getCertificate(context: Context): Certificate {
        ensureProvider()
        val dir = File(context.filesDir, DIR)
        val certFile = File(dir, CERT_FILE)
        if (certFile.exists()) {
            try {
                return CertificateFactory.getInstance("X.509")
                    .generateCertificate(certFile.inputStream())
            } catch (_: Exception) {
                // Jatuh ke pembuatan ulang di bawah.
            }
        }
        getOrCreate(context)
        return CertificateFactory.getInstance("X.509")
            .generateCertificate(File(dir, CERT_FILE).inputStream())
    }

    private fun ensureProvider() {
        if (Security.getProvider("SC") == null) {
            Security.addProvider(BouncyCastleProvider())
        }
    }

    private fun generate(): KeyPair {
        val generator = KeyPairGenerator.getInstance("RSA")
        generator.initialize(2048, SecureRandom())
        return generator.generateKeyPair()
    }

    private fun generateCertificate(keyPair: KeyPair): Certificate {
        val subject = X500Name("CN=DevMCP")
        val serial = BigInteger(64, SecureRandom())
        val now = Date()
        val expiry = Date(now.time + 10L * 365 * 24 * 60 * 60 * 1000)
        val builder = JcaX509v3CertificateBuilder(
            subject, serial, now, expiry, subject, keyPair.public
        )
        val signer = JcaContentSignerBuilder("SHA256withRSA")
            .setProvider("SC")
            .build(keyPair.private)
        return JcaX509CertificateConverter()
            .setProvider("SC")
            .getCertificate(builder.build(signer))
    }
}

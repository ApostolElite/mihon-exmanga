import com.android.apksig.ApkSigner
import com.android.apksig.ApkVerifier
import java.io.File
import java.security.KeyStore
import java.security.PrivateKey
import java.security.MessageDigest
import java.security.cert.X509Certificate

fun main(args: Array<String>) {
    val pass = System.getenv("KEY_PASS").toCharArray()
    val ks = KeyStore.getInstance("PKCS12")
    File(args[0]).inputStream().use { ks.load(it,pass) }
    val cert = ks.getCertificate("exmanga") as X509Certificate
    val signer = ApkSigner.SignerConfig.Builder("exmanga", ks.getKey("exmanga",pass) as PrivateKey,listOf(cert)).build()
    val output = File(args[2])
    ApkSigner.Builder(listOf(signer)).setInputApk(File(args[1])).setOutputApk(output)
        .setMinSdkVersion(26).setV1SigningEnabled(false).setV2SigningEnabled(true)
        .setV3SigningEnabled(true).setV4SigningEnabled(false).build().sign()
    val check = ApkVerifier.Builder(output).build().verify()
    check(check.isVerified && check.isVerifiedUsingV2Scheme && check.isVerifiedUsingV3Scheme) { check.errors }
    println(MessageDigest.getInstance("SHA-256").digest(check.signerCertificates.first().encoded).joinToString("") { "%02x".format(it) })
}

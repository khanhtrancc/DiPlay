package com.shilapi.relay

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.os.Build
import java.security.MessageDigest

/** Checks, on the source side, that the other end of the local socket is the Relay Hub. */
object HubIdentity {
    /**
     * Null when [uid] belongs to [SourceAttach.HUB_PACKAGE] and, if [pinnedSha256] is not empty, the
     * hub's signing certificate is one of them; otherwise why not.
     */
    fun problem(context: Context, uid: Int, pinnedSha256: Set<String>): String? {
        val packages = context.packageManager.getPackagesForUid(uid)?.toList().orEmpty()
        if (SourceAttach.HUB_PACKAGE !in packages) return "socket peer uid $uid is not the Relay Hub ($packages)"
        if (pinnedSha256.isEmpty()) return null
        val found = certificates(context, SourceAttach.HUB_PACKAGE).map(::sha256)
        if (found.none { it in pinnedSha256.map(String::lowercase) }) return "Relay Hub is signed by $found, not a pinned key"
        return null
    }

    @SuppressLint("PackageManagerGetSignatures")
    private fun certificates(context: Context, packageName: String): List<Signature> {
        val manager = context.packageManager
        return if (Build.VERSION.SDK_INT >= 28) {
            val info = manager.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES)
            info.signingInfo?.apkContentsSigners?.toList().orEmpty()
        } else {
            @Suppress("DEPRECATION")
            manager.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures?.toList().orEmpty()
        }
    }

    fun sha256(signature: Signature): String =
        MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
}

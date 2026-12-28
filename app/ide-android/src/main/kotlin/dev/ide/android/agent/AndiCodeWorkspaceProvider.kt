package dev.ide.android.agent

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.content.pm.PackageManager
import android.os.Build
import dev.ide.android.AndroidIde
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * Narrow file transport for AndiCode's mirrored workspace.
 *
 * It exposes only projects below CodeAssist's own projects directory, and only to the installed
 * AndiCode package. File bytes travel through file descriptors, not Binder Bundles.
 */
class AndiCodeWorkspaceProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        requireAuthorizedCaller()
        val root = resolveProjectRoot(extras?.getString(KEY_ROOT))
        val result = Bundle()
        when (method) {
            METHOD_LIST -> {
                val directory = resolveChild(root, extras?.getString(KEY_PATH).orEmpty())
                require(directory.isDirectory) { "Workspace path is not a directory." }
                val entries = JSONArray()
                directory.listFiles().orEmpty().sortedBy { it.name }.forEach { child ->
                    if (!isSafeChild(root, child) || child.name in ignoredDirectories) return@forEach
                    if (!child.isFile && !child.isDirectory) return@forEach
                    val entry = JSONObject()
                        .put("name", child.name)
                        .put("directory", child.isDirectory)
                        .put("size", if (child.isFile) child.length() else 0L)
                    if (child.isFile) entry.put("sha256", sha256(child))
                    entries.put(entry)
                }
                result.putString(KEY_ENTRIES, entries.toString())
            }
            METHOD_DELETE -> {
                val relative = extras?.getString(KEY_PATH).orEmpty()
                val file = resolveChild(root, relative)
                val expected = extras?.getString(KEY_EXPECTED_SHA).orEmpty()
                val current = if (file.isFile) sha256(file) else null
                if (current != expected || !file.delete()) {
                    result.putBoolean(KEY_OK, false)
                    result.putString(KEY_ERROR, "Workspace file changed or could not be deleted: $relative")
                } else {
                    result.putBoolean(KEY_OK, true)
                }
            }
            else -> error("Unsupported workspace provider operation: $method")
        }
        return result
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        requireAuthorizedCaller()
        val root = resolveProjectRoot(uri.getQueryParameter(KEY_ROOT))
        val relative = uri.getQueryParameter(KEY_PATH).orEmpty()
        val file = resolveChild(root, relative)
        return when (mode) {
            "r" -> {
                require(file.isFile) { "Workspace file does not exist: $relative" }
                ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            }
            "w", "wt" -> {
                val expected = uri.getQueryParameter(KEY_EXPECTED_SHA).orEmpty()
                val current = if (file.isFile) sha256(file) else MISSING_SHA
                require(current == expected) { "Workspace file changed before AndiCode could write: $relative" }
                file.parentFile?.mkdirs()
                ParcelFileDescriptor.open(
                    file,
                    ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE or
                        ParcelFileDescriptor.MODE_WRITE_ONLY,
                )
            }
            else -> error("Unsupported workspace file mode: $mode")
        }
    }

    private fun requireAuthorizedCaller() {
        val uid = Binder.getCallingUid()
        val appContext = requireNotNull(context)
        val packageManager = appContext.packageManager
        val packages = packageManager.getPackagesForUid(uid).orEmpty()
        val certificateDigests = runCatching {
            signingCertificateDigests(packageManager, ANDICODE_PACKAGE)
        }.getOrDefault(emptySet())
        check(isTrustedAndiCodeCaller(packages.toSet(), certificateDigests)) {
            "Only the trusted AndiCode signing identity may access the CodeAssist workspace bridge."
        }
    }

    @Suppress("DEPRECATION")
    private fun signingCertificateDigests(
        packageManager: PackageManager,
        packageToCheck: String,
    ): Set<String> {
        val packageInfo =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageManager.getPackageInfo(packageToCheck, PackageManager.GET_SIGNING_CERTIFICATES)
            } else {
                packageManager.getPackageInfo(packageToCheck, PackageManager.GET_SIGNATURES)
            }
        val signatures =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo.signingInfo?.apkContentsSigners.orEmpty()
            } else {
                packageInfo.signatures.orEmpty()
            }
        return signatures.map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray())
                .joinToString("") { "%02x".format(it) }
        }.toSet()
    }

    private fun resolveProjectRoot(raw: String?): File {
        require(!raw.isNullOrBlank()) { "Missing CodeAssist project root." }
        val root = File(raw).canonicalFile
        val projects = AndroidIde.projectsDir(requireNotNull(context)).canonicalFile
        require(root.path.startsWith(projects.path + File.separator) && root.isDirectory) {
            "Requested path is not an existing CodeAssist project."
        }
        return root
    }

    private fun resolveChild(root: File, relative: String): File {
        require(!relative.startsWith("/") && relative.split('/').none { it == ".." || it == "." }) {
            "Workspace path must stay relative to the project."
        }
        val target = if (relative.isEmpty()) root else File(root, relative).canonicalFile
        require(target == root || target.path.startsWith(root.path + File.separator)) {
            "Workspace path escapes the project root."
        }
        return target
    }

    private fun isSafeChild(root: File, child: File): Boolean {
        val canonical = runCatching { child.canonicalFile }.getOrNull() ?: return false
        return canonical.path.startsWith(root.path + File.separator) &&
            canonical == child.absoluteFile.toPath().normalize().toFile()
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    private companion object {
        const val ANDICODE_PACKAGE = "com.yugahashimoto.andcode"
        const val KEY_ROOT = "root"
        const val KEY_PATH = "path"
        const val KEY_ENTRIES = "entries"
        const val KEY_EXPECTED_SHA = "expected_sha"
        const val KEY_OK = "ok"
        const val KEY_ERROR = "error"
        const val METHOD_LIST = "list"
        const val METHOD_DELETE = "delete"
        const val MISSING_SHA = "__missing__"
        val ignoredDirectories = setOf(
            ".gradle", ".kotlin", ".idea", "build", "node_modules", ".cxx", ".externalNativeBuild", "out",
        )
    }
}


internal val TRUSTED_ANDICODE_CERTIFICATES = setOf(
    "9e1a97023fe651a1168a067f40d8a29ccdf82b5072f6515739ad5c3466526a71",
)

internal fun isTrustedAndiCodeCaller(
    uidPackages: Set<String>,
    certificateSha256: Set<String>,
): Boolean =
    "com.yugahashimoto.andcode" in uidPackages &&
        certificateSha256.any(TRUSTED_ANDICODE_CERTIFICATES::contains)

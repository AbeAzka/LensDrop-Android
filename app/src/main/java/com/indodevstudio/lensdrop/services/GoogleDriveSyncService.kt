package com.indodevstudio.lensdrop.services

import android.content.Context
import android.webkit.MimeTypeMap
import com.google.android.gms.auth.api.signin.GoogleSignIn
import com.google.android.gms.auth.api.signin.GoogleSignInAccount
import com.google.android.gms.auth.api.signin.GoogleSignInOptions
import com.google.android.gms.common.api.Scope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File

data class DriveFolderItem(
    val id: String,
    val name: String
)

class GoogleDriveSyncService(private val context: Context) {

    private val client = OkHttpClient()
    private val prefs = context.getSharedPreferences("lensdrop_drive_prefs", Context.MODE_PRIVATE)

    companion object {
        const val DRIVE_FILE_SCOPE = "https://www.googleapis.com/auth/drive.file"
        private const val KEY_ROOT_FOLDER_ID = "selected_drive_folder_id"
        private const val KEY_ROOT_FOLDER_NAME = "selected_drive_folder_name"
    }

    fun getSelectedDriveFolder(): DriveFolderItem? {
        val id = prefs.getString(KEY_ROOT_FOLDER_ID, null) ?: return null
        val name = prefs.getString(KEY_ROOT_FOLDER_NAME, "LensDrop") ?: "LensDrop"
        return DriveFolderItem(id, name)
    }

    fun saveSelectedDriveFolder(folder: DriveFolderItem?) {
        prefs.edit().apply {
            if (folder == null) {
                remove(KEY_ROOT_FOLDER_ID)
                remove(KEY_ROOT_FOLDER_NAME)
            } else {
                putString(KEY_ROOT_FOLDER_ID, folder.id)
                putString(KEY_ROOT_FOLDER_NAME, folder.name)
            }
            apply()
        }
    }

    fun getSignInIntent() = GoogleSignIn.getClient(
        context,
        GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN)
            .requestEmail()
            .requestScopes(Scope(DRIVE_FILE_SCOPE))
            .build()
    ).signInIntent

    fun getSignedInAccount(): GoogleSignInAccount? {
        val acc = GoogleSignIn.getLastSignedInAccount(context) ?: return null
        return if (GoogleSignIn.hasPermissions(acc, Scope(DRIVE_FILE_SCOPE))) acc else null
    }

    suspend fun signOut() {
        saveSelectedDriveFolder(null)
        GoogleSignIn.getClient(
            context,
            GoogleSignInOptions.Builder(GoogleSignInOptions.DEFAULT_SIGN_IN).build()
        ).signOut().await()
    }

    private suspend fun getAccessToken(): String = withContext(Dispatchers.IO) {
        val account = getSignedInAccount()?.account
            ?: throw IllegalStateException("Akun Google Drive belum login.")
        com.google.android.gms.auth.GoogleAuthUtil.getToken(
            context,
            account,
            "oauth2:$DRIVE_FILE_SCOPE"
        )
    }

    /** Mengambil daftar folder yang dibuat/diakses aplikasi di Google Drive */
    suspend fun listDriveFolders(parentId: String = "root"): List<DriveFolderItem> = withContext(Dispatchers.IO) {
        val token = getAccessToken()
        val query = "'$parentId' in parents and mimeType='application/vnd.google-apps.folder' and trashed=false"
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val url = "https://www.googleapis.com/drive/v3/files?q=$encodedQuery&fields=files(id,name)&orderBy=name"

        val req = Request.Builder()
            .url(url)
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("Gagal memuat folder Drive (${resp.code})")
            val files = JSONObject(body).optJSONArray("files") ?: return@withContext emptyList()
            val result = mutableListOf<DriveFolderItem>()
            for (i in 0 until files.length()) {
                val obj = files.getJSONObject(i)
                result.add(DriveFolderItem(obj.getString("id"), obj.getString("name")))
            }
            result
        }
    }

    /** Membuat folder baru di Google Drive */
    suspend fun createFolder(folderName: String, parentId: String = "root"): DriveFolderItem = withContext(Dispatchers.IO) {
        val token = getAccessToken()
        val id = createFolderInternal(token, folderName, parentId)
        DriveFolderItem(id, folderName)
    }

    /** Memastikan hierarki subfolder sortir berada di dalam folder induk pilihan pengguna */
    suspend fun ensureHierarchy(relativeSubPath: String): String = withContext(Dispatchers.IO) {
        val token = getAccessToken()
        val baseRootId = getSelectedDriveFolder()?.id ?: findOrCreateFolder(token, "LensDrop", "root")
        if (relativeSubPath.isBlank()) return@withContext baseRootId

        var currentParent = baseRootId
        val segments = relativeSubPath.split("/").filter { it.isNotBlank() }
        for (segment in segments) {
            currentParent = findOrCreateFolder(token, segment, currentParent)
        }
        currentParent
    }

    private fun findOrCreateFolder(token: String, name: String, parentId: String): String {
        val safeName = name.replace("'", "\\'")
        val query = "name='$safeName' and '$parentId' in parents and mimeType='application/vnd.google-apps.folder' and trashed=false"
        val encodedQuery = java.net.URLEncoder.encode(query, "UTF-8")
        val searchReq = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?q=$encodedQuery&fields=files(id,name)")
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()

        client.newCall(searchReq).execute().use { resp ->
            if (resp.isSuccessful) {
                val files = JSONObject(resp.body?.string().orEmpty()).optJSONArray("files")
                if (files != null && files.length() > 0) {
                    return files.getJSONObject(0).getString("id")
                }
            }
        }
        return createFolderInternal(token, name, parentId)
    }

    private fun createFolderInternal(token: String, name: String, parentId: String): String {
        val metaJson = JSONObject().apply {
            put("name", name)
            put("mimeType", "application/vnd.google-apps.folder")
            put("parents", org.json.JSONArray().put(parentId))
        }
        val createReq = Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files?fields=id")
            .addHeader("Authorization", "Bearer $token")
            .post(metaJson.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        client.newCall(createReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("Gagal membuat folder Drive: $body")
            return JSONObject(body).getString("id")
        }
    }

    suspend fun uploadFile(file: File, targetFolderId: String): String = withContext(Dispatchers.IO) {
        val token = getAccessToken()
        val ext = file.extension.lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"

        val metadataJson = JSONObject().apply {
            put("name", file.name)
            put("parents", org.json.JSONArray().put(targetFolderId))
        }.toString()

        val multipartBody = MultipartBody.Builder()
            .setType("multipart/related".toMediaType())
            .addPart(metadataJson.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .addPart(file.asRequestBody(mime.toMediaType()))
            .build()

        val req = Request.Builder()
            .url("https://www.googleapis.com/upload/drive/v3/files?uploadType=multipart&fields=id")
            .addHeader("Authorization", "Bearer $token")
            .post(multipartBody)
            .build()

        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException("Upload Drive gagal (${resp.code}): $body")
            JSONObject(body).getString("id")
        }
    }

    /**
     * Mengubah izin folder hasil upload di Google Drive agar dapat diakses siapa saja yang memiliki tautan
     * (Anyone with the link -> Viewer), lalu mengembalikan URL siap bagikan.
     */
    suspend fun makeFolderShareableAndGetLink(folderId: String): String = withContext(Dispatchers.IO) {
        val token = getAccessToken() // Gunakan helper token yang sudah ada di GoogleDriveSyncService

        // 1. Tambahkan permission public reader ("anyone" -> "reader")
        val permBodyJson = """{"role":"reader","type":"anyone"}"""
        val permRequest = okhttp3.Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$folderId/permissions")
            .addHeader("Authorization", "Bearer $token")
            .post(
                permBodyJson.toRequestBody("application/json; charset=utf-8".toMediaType())
            )
            .build()

        client.newCall(permRequest).execute().use { resp ->
            if (!resp.isSuccessful) {
                val err = resp.body?.string().orEmpty()
                throw IllegalStateException("Failed to set Drive folder permission (${resp.code}): $err")
            }
        }

        // 2. Ambil webViewLink resmi dari metadata folder
        val metaRequest = okhttp3.Request.Builder()
            .url("https://www.googleapis.com/drive/v3/files/$folderId?fields=webViewLink")
            .addHeader("Authorization", "Bearer $token")
            .get()
            .build()

        client.newCall(metaRequest).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (resp.isSuccessful) {
                val link = org.json.JSONObject(raw).optString("webViewLink")
                if (link.isNotBlank()) return@withContext link
            }
        }

        // Fallback URL standar Google Drive folder
        "https://drive.google.com/drive/folders/$folderId?usp=sharing"
    }
}
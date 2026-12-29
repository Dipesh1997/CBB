package g.p.cbb.utils

import android.accounts.Account
import android.content.Context
import android.util.Log
import android.widget.Toast
import com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAccountCredential
import com.google.api.client.googleapis.extensions.android.gms.auth.UserRecoverableAuthIOException
import com.google.api.client.http.javanet.NetHttpTransport
import com.google.api.client.json.gson.GsonFactory
import com.google.api.services.drive.Drive
import com.google.api.services.drive.DriveScopes
import com.google.api.services.sheets.v4.Sheets
import com.google.api.services.sheets.v4.SheetsScopes
import com.google.api.services.sheets.v4.model.ValueRange
import dagger.hilt.android.qualifiers.ApplicationContext
import g.p.cbb.data.dao.*
import g.p.cbb.data.entity.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.*
import javax.inject.Inject
import javax.inject.Singleton

// Absolute Master Spreadsheet Lock - v21 Replica
private const val FIXED_SPREADSHEET_ID = "1tTnbqhjkKLSvQxm3rI-rHCue_oRhWIjgzgZQsySuR58"

@Singleton
class CloudSyncManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val customerDao: CustomerDao,
    private val transactionDao: TransactionDao,
    private val authManager: GoogleAuthManager,
    private val tombstoneDao: TombstoneDao,
    private val activityLogDao: ActivityLogDao,
    private val settingsRepository: g.p.cbb.repository.SettingsRepository
) {
    private val transport = NetHttpTransport()
    private val jsonFactory = GsonFactory.getDefaultInstance()
    private val syncLock = Mutex()

    private fun getSheetsService(email: String): Sheets {
        val token = authManager.accessToken.value
        val requestInitializer = if (!token.isNullOrEmpty()) {
            com.google.api.client.http.HttpRequestInitializer { request ->
                request.headers.authorization = "Bearer $token"
            }
        } else {
            GoogleAccountCredential.usingOAuth2(context, listOf(SheetsScopes.SPREADSHEETS, DriveScopes.DRIVE_FILE)).apply {
                val targetEmail = email.trim()
                val account = findSystemAccount(targetEmail)
                if (account != null) selectedAccount = account else selectedAccountName = targetEmail
            }
        }
        return Sheets.Builder(transport, jsonFactory, requestInitializer)
            .setApplicationName("Udaari Ledger")
            .build()
    }

    private fun getDriveService(email: String): Drive {
        val token = authManager.accessToken.value
        val requestInitializer = if (!token.isNullOrEmpty()) {
            com.google.api.client.http.HttpRequestInitializer { request ->
                request.headers.authorization = "Bearer $token"
            }
        } else {
            GoogleAccountCredential.usingOAuth2(context, listOf(SheetsScopes.SPREADSHEETS, DriveScopes.DRIVE_FILE)).apply {
                val targetEmail = email.trim()
                val account = findSystemAccount(targetEmail)
                if (account != null) selectedAccount = account else selectedAccountName = targetEmail
            }
        }
        return Drive.Builder(transport, jsonFactory, requestInitializer)
            .setApplicationName("Udaari Ledger")
            .build()
    }

    private fun findSystemAccount(email: String): Account? {
        if (email.isBlank()) return null
        return try {
            val am = android.accounts.AccountManager.get(context)
            val accounts = am.getAccountsByType("com.google")
            accounts.find { it.name.equals(email, ignoreCase = true) }
        } catch (e: Exception) {
            Log.e("CloudSync", "Error searching system accounts: ${e.message}")
            null
        }
    }

    suspend fun fullSync(forcePull: Boolean = false) = syncLock.withLock {
        withContext(Dispatchers.IO) {
            Log.i("CloudSync", "--- MASTER v21 REPLICA SYNC START (ForcePull: $forcePull) ---")
            
            val am = android.accounts.AccountManager.get(context)
            val accounts = try { am.getAccountsByType("com.google") } catch (e: Exception) { emptyArray() }
            
            var email = authManager.userEmail.value
            if (email.isNullOrEmpty()) {
                if (accounts.isNotEmpty()) {
                    email = accounts[0].name
                    authManager.forceAccountLink(email)
                    Log.i("CloudSync", "Auto-linked device Google account: $email")
                } else {
                    throw Exception("No Google account found on device. Please sign in.")
                }
            } else {
                val match = accounts.find { it.name.equals(email, ignoreCase = true) }
                if (match != null) {
                    email = match.name
                }
            }
            
            val sheets = getSheetsService(email)
            val drive = getDriveService(email)

            try {
                val spreadsheetId = resolveSpreadsheetId(sheets, drive, email)
                require(spreadsheetId.length > 5) { "FATAL: Spreadsheet ID is invalid!" }
                
                // Perfect Parity: Ensure headers are 13 columns for Transactions
                GoogleSheetsHelper.setupSheets(sheets, spreadsheetId)

                // Push phase
                pushCustomers(sheets, spreadsheetId, drive)
                pushTransactions(sheets, spreadsheetId, drive)
                pushHistory(sheets, spreadsheetId)
                pushTombstones(sheets, spreadsheetId)

                // Pull phase
                val pulledCustomers = pullCustomers(sheets, spreadsheetId, drive, forcePull)
                val pulledTransactions = pullTransactions(sheets, spreadsheetId, drive, forcePull)
                val pulledTrash = pullTombstones(sheets, spreadsheetId)
                
                if (pulledTransactions > 0 || pulledCustomers > 0) {
                    NotificationHelper.showSyncUpdateNotification(
                        context,
                        "Udaari Ledger: Database Updated",
                        "Synced $pulledTransactions transaction(s) and $pulledCustomers customer(s) from team sync."
                    )
                }

                Log.i("CloudSync", "Sync Completed: $pulledCustomers customers, $pulledTransactions transactions, $pulledTrash trash items pulled for $email")
            } catch (e: UserRecoverableAuthIOException) {
                throw e
            } catch (e: com.google.api.client.googleapis.extensions.android.gms.auth.GoogleAuthIOException) {
                val cause = e.cause
                if (cause is com.google.android.gms.auth.UserRecoverableAuthException) {
                    throw UserRecoverableAuthIOException(cause)
                }
                throw e
            } catch (e: com.google.android.gms.auth.UserRecoverableAuthException) {
                throw UserRecoverableAuthIOException(e)
            } catch (e: com.google.api.client.googleapis.json.GoogleJsonResponseException) {
                throw e
            } catch (e: Exception) {
                val cause = e.cause
                if (cause is UserRecoverableAuthIOException) {
                    throw cause
                }
                if (cause is com.google.android.gms.auth.UserRecoverableAuthException) {
                    throw UserRecoverableAuthIOException(cause)
                }
                if (cause is com.google.api.client.googleapis.json.GoogleJsonResponseException) {
                    throw cause
                }
                Log.e("CloudSync", "Sync Fatal Error: ${e.message}")
                e.printStackTrace()
                throw e 
            }
        }
    }

    private suspend fun pushCustomers(sheets: Sheets, spreadsheetId: String, drive: Drive) {
        val unsynced = customerDao.getUnsyncedCustomers()
        unsynced.forEach { customer ->
            val serverId = customer.serverId ?: UUID.randomUUID().toString()
            if (customer.serverId == null) customerDao.updateServerId(customer.id, serverId)

            var profileDriveFileId = customer.profileDriveFileId ?: ""
            customer.profileImageUri?.let { path ->
                val file = ImageResolver.getLocalFile(path)
                if (file != null && file.exists()) {
                    if (profileDriveFileId.isEmpty()) {
                        val uploadFile = ImageUtils.getCompressedFileForUpload(context, file)
                        val targetFolderId = resolveDriveFolderId(drive)
                        val uploadedId = GoogleDriveHelper.uploadFile(drive, uploadFile, targetFolderId)
                        if (uploadedId.isNotEmpty()) {
                            profileDriveFileId = uploadedId
                            customerDao.updateProfileDriveFileId(customer.id, profileDriveFileId)
                        }
                    }
                }
            }

            val row = listOf(
                customer.id.toString(),
                customer.name,
                customer.phone,
                customer.address,
                customer.totalBalance.toString(),
                customer.isBadDebt.toString(),
                customer.createdBy,
                customer.lastUpdated.toString(),
                serverId,
                profileDriveFileId
            )
            if (updateOrAppendRow(sheets, spreadsheetId, "Customers", serverId, row, 8)) {
                customerDao.markSynced(customer.id, serverId)
            }
        }
    }

    private suspend fun pushTransactions(sheets: Sheets, spreadsheetId: String, drive: Drive) {
        val unsynced = transactionDao.getUnsyncedTransactions()
        unsynced.forEach { tx ->
            val serverId = tx.serverId ?: UUID.randomUUID().toString()
            if (tx.serverId == null) transactionDao.updateServerId(tx.id, serverId)
            
            val customerServerId = customerDao.getCustomerById(tx.customerId)?.serverId ?: return@forEach

            var driveFileId = tx.driveFileId ?: ""
            tx.attachmentPath?.let { path ->
                val file = java.io.File(path)
                if (file.exists()) {
                    val uploadFile = ImageUtils.getCompressedFileForUpload(context, file)
                    val targetFolderId = resolveDriveFolderId(drive)
                    driveFileId = GoogleDriveHelper.uploadFile(drive, uploadFile, targetFolderId)
                    transactionDao.updateDriveFileId(tx.id, driveFileId)
                }
            }
            
            // Web Parity: Col 6: Image, Col 7: Link, Col 8: DriveID, Col 9: ParentID
            val preview = if (driveFileId.isNotEmpty()) "=IMAGE(\"https://drive.google.com/thumbnail?id=$driveFileId\")" else ""
            val link = if (driveFileId.isNotEmpty()) "=HYPERLINK(\"https://drive.google.com/file/d/$driveFileId/view\", \"View\")" else ""

            val row = listOf(
                tx.id.toString(), 
                customerServerId, 
                tx.amount.toString(), 
                tx.type.name, 
                tx.timestamp.toString(), 
                tx.note, 
                preview, 
                link, 
                driveFileId, 
                tx.parentServerId ?: "", 
                tx.createdBy, 
                tx.lastUpdated.toString(), 
                serverId
            )
            
            if (updateOrAppendRow(sheets, spreadsheetId, "Transactions", serverId, row, 12)) {
                transactionDao.markSynced(tx.id, serverId)
            }
        }
    }

    private suspend fun pushHistory(sheets: Sheets, spreadsheetId: String) {
        val unsynced = activityLogDao.getUnsyncedLogs()
        unsynced.forEach { log ->
            val serverId = log.serverId ?: UUID.randomUUID().toString()
            if (log.serverId == null) activityLogDao.updateServerId(log.id, serverId)
            val row = listOf(log.id.toString(), log.timestamp.toString(), log.description, log.isCloudUpdate.toString(), serverId)
            if (updateOrAppendRow(sheets, spreadsheetId, "History", serverId, row, 4)) {
                activityLogDao.markSynced(log.id, serverId)
            }
        }
    }

    private suspend fun pushTombstones(sheets: Sheets, spreadsheetId: String) {
        val unsynced = tombstoneDao.getUnsyncedTombstones()
        unsynced.forEach { ts ->
            ts.originalServerId?.let { serverId ->
                val sheetName = when (ts.tableName) {
                    "customers" -> "Customers"
                    "transactions" -> "Transactions"
                    else -> null
                }
                val colIndex = when (ts.tableName) {
                    "customers" -> 8
                    "transactions" -> 12
                    else -> -1
                }
                if (sheetName != null && colIndex != -1) deleteRowByServerId(sheets, spreadsheetId, sheetName, serverId, colIndex)
            }
            val row = listOf(ts.summary, ts.tableName, ts.originalServerId ?: "", ts.timestamp.toString(), ts.contentJson)
            sheets.spreadsheets().values().append(spreadsheetId, "'Trash'!A1", ValueRange().setValues(listOf(row))).setValueInputOption("USER_ENTERED").execute()
            tombstoneDao.markSynced(ts.id)
        }
    }

    private suspend fun updateOrAppendRow(sheets: Sheets, spreadsheetId: String, sheetName: String, serverId: String, row: List<Any>, serverIdColIndex: Int): Boolean {
        try {
            val safeSheetRange = "'$sheetName'!A:Z"
            val values = sheets.spreadsheets().values().get(spreadsheetId, safeSheetRange).execute().getValues()
            var rowIndex = -1
            val targetSid = serverId.trim()
            if (values != null) {
                for (i in values.indices) {
                    if (values[i].size > serverIdColIndex && values[i][serverIdColIndex].toString().trim() == targetSid) {
                        rowIndex = i + 1
                        break
                    }
                }
            }
            if (rowIndex != -1) {
                sheets.spreadsheets().values().update(spreadsheetId, "'$sheetName'!A$rowIndex", ValueRange().setValues(listOf(row))).setValueInputOption("USER_ENTERED").execute()
            } else {
                sheets.spreadsheets().values().append(spreadsheetId, "'$sheetName'!A1", ValueRange().setValues(listOf(row))).setValueInputOption("USER_ENTERED").execute()
            }
            return true
        } catch (e: Exception) { 
            Log.e("CloudSync", "Error updating $sheetName: ${e.message}")
            return false 
        }
    }

    private suspend fun deleteRowByServerId(sheets: Sheets, spreadsheetId: String, sheetName: String, serverId: String, serverIdColIndex: Int) {
        try {
            val values = sheets.spreadsheets().values().get(spreadsheetId, "'$sheetName'!A:Z").execute().getValues() ?: return
            val targetSid = serverId.trim()
            for (i in values.indices) {
                if (values[i].size > serverIdColIndex && values[i][serverIdColIndex].toString().trim() == targetSid) {
                    sheets.spreadsheets().values().clear(spreadsheetId, "'$sheetName'!A${i+1}:Z${i+1}", com.google.api.services.sheets.v4.model.ClearValuesRequest()).execute()
                    break
                }
            }
        } catch (e: Exception) {
             Log.e("CloudSync", "Error deleting from $sheetName: ${e.message}")
        }
    }

    private suspend fun pullCustomers(sheets: Sheets, spreadsheetId: String, drive: Drive, forcePull: Boolean = false): Int {
        val rawValues = sheets.spreadsheets().values().get(spreadsheetId, "'Customers'!A:Z").execute().getValues() ?: return 0
        if (rawValues.size <= 1) return 0
        val rows = rawValues.drop(1)
        var count = 0
        val profileFolder = StorageManager.getProfileFolder(context)
        rows.forEach { row ->
            if (row.size < 2) return@forEach
            val idStr = row.getOrNull(0)?.toString()?.trim() ?: ""
            val name = row.getOrNull(1)?.toString()?.trim() ?: ""
            if (name.isEmpty()) return@forEach

            val phone = row.getOrNull(2)?.toString()?.trim() ?: ""
            val address = row.getOrNull(3)?.toString()?.trim() ?: ""
            val totalBalance = row.getOrNull(4)?.toString()?.trim()?.toDoubleOrNull() ?: 0.0
            val isBadDebt = row.getOrNull(5)?.toString()?.trim()?.lowercase() == "true"
            val createdBy = row.getOrNull(6)?.toString()?.trim() ?: "unknown"
            val last = row.getOrNull(7)?.toString()?.trim()?.toLongOrNull() ?: System.currentTimeMillis()
            val sid = row.getOrNull(8)?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: "cust_$idStr"
            val rawDriveOrPath = row.getOrNull(9)?.toString()?.trim()?.takeIf { it.isNotEmpty() }

            var profileDriveFileId: String? = null
            if (rawDriveOrPath != null && !rawDriveOrPath.contains("/") && !rawDriveOrPath.contains("\\") && !rawDriveOrPath.startsWith("content:") && !rawDriveOrPath.startsWith("file:")) {
                profileDriveFileId = rawDriveOrPath
            }

            val local = customerDao.getCustomerByServerId(sid) 
                ?: customerDao.getCustomersListSync().find { it.name.equals(name, ignoreCase = true) }

            var localProfilePath = local?.profileImageUri
            val localFileExists = ImageResolver.getLocalFile(localProfilePath) != null

            if (!localFileExists && !profileDriveFileId.isNullOrEmpty()) {
                try {
                    val targetFile = java.io.File(profileFolder, "profile_${profileDriveFileId.trim()}.jpg")
                    if (!targetFile.exists() || targetFile.length() == 0L) {
                        val outputStream = java.io.FileOutputStream(targetFile)
                        drive.files().get(profileDriveFileId.trim()).executeMediaAndDownloadTo(outputStream)
                        outputStream.close()
                    }
                    if (targetFile.exists() && targetFile.length() > 0) {
                        localProfilePath = targetFile.absolutePath
                    }
                } catch (e: Exception) {
                    Log.w("CloudSync", "Failed to download profile image $profileDriveFileId: ${e.message}")
                }
            }

            if (forcePull || local == null || last > local.lastUpdated) {
                val customer = Customer(
                    id = local?.id ?: 0,
                    name = name,
                    phone = phone,
                    address = address,
                    totalBalance = totalBalance,
                    isBadDebt = isBadDebt,
                    createdBy = createdBy,
                    lastUpdated = last,
                    syncStatus = 0,
                    serverId = sid,
                    profileImageUri = localProfilePath,
                    profileDriveFileId = profileDriveFileId ?: local?.profileDriveFileId
                )
                customerDao.insertCustomer(customer)
                count++
            }
        }
        return count
    }

    private suspend fun pullTransactions(sheets: Sheets, spreadsheetId: String, drive: Drive, forcePull: Boolean = false): Int {
        val rawValues = sheets.spreadsheets().values().get(spreadsheetId, "'Transactions'!A:Z").execute().getValues() ?: return 0
        if (rawValues.size <= 1) return 0
        val rows = rawValues.drop(1)
        var count = 0
        rows.forEach { row ->
            if (row.size < 3) return@forEach
            val txIdStr = row.getOrNull(0)?.toString()?.trim() ?: ""
            val cid = row.getOrNull(1)?.toString()?.trim() ?: ""
            if (cid.isEmpty()) return@forEach
            
            val cust = customerDao.getCustomerByServerId(cid)
                ?: customerDao.getCustomersListSync().find { it.id.toString() == cid || it.serverId == cid }
                ?: return@forEach

            val amount = row.getOrNull(2)?.toString()?.trim()?.toDoubleOrNull() ?: 0.0
            val typeStr = row.getOrNull(3)?.toString()?.trim() ?: "DEBIT"
            val type = try { TransactionType.valueOf(typeStr.uppercase()) } catch (e: Exception) { TransactionType.DEBIT }
            val timestamp = row.getOrNull(4)?.toString()?.trim()?.toLongOrNull() ?: System.currentTimeMillis()
            val note = row.getOrNull(5)?.toString() ?: ""
            val driveFileId = row.getOrNull(8)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val parentServerId = row.getOrNull(9)?.toString()?.trim()?.takeIf { it.isNotEmpty() }
            val createdBy = row.getOrNull(10)?.toString()?.trim() ?: "unknown"
            val last = row.getOrNull(11)?.toString()?.trim()?.toLongOrNull() ?: timestamp
            val sid = row.getOrNull(12)?.toString()?.trim()?.takeIf { it.isNotEmpty() } ?: "tx_$txIdStr"

            val local = transactionDao.getTransactionByServerId(sid)

            if (forcePull || local == null || last > local.lastUpdated) {
                var localAttachmentPath = local?.attachmentPath
                val localFileExists = ImageResolver.getLocalFile(localAttachmentPath) != null
                if (!localFileExists && !driveFileId.isNullOrEmpty()) {
                    try {
                        val attachmentFolder = StorageManager.getAttachmentFolder(context)
                        val targetFile = java.io.File(attachmentFolder, "receipt_${driveFileId.trim()}.jpg")
                        if (!targetFile.exists() || targetFile.length() == 0L) {
                            val outputStream = java.io.FileOutputStream(targetFile)
                            drive.files().get(driveFileId.trim()).executeMediaAndDownloadTo(outputStream)
                            outputStream.close()
                        }
                        if (targetFile.exists() && targetFile.length() > 0) {
                            localAttachmentPath = targetFile.absolutePath
                        }
                    } catch (e: Exception) {
                        Log.w("CloudSync", "Failed to download receipt image $driveFileId: ${e.message}")
                    }
                }

                val parentTx = parentServerId?.let { transactionDao.getTransactionByServerId(it) }

                val tx = Transaction(
                    id = local?.id ?: 0,
                    customerId = cust.id,
                    amount = amount,
                    type = type,
                    timestamp = timestamp,
                    note = note,
                    attachmentPath = localAttachmentPath,
                    createdBy = createdBy,
                    lastUpdated = last,
                    syncStatus = 0,
                    serverId = sid,
                    driveFileId = driveFileId,
                    parentTransactionId = parentTx?.id ?: local?.parentTransactionId,
                    parentServerId = parentServerId
                )
                transactionDao.insertTransaction(tx)
                count++
            }
        }
        return count
    }

    private suspend fun pullTombstones(sheets: Sheets, spreadsheetId: String): Int {
        val rawValues = try {
            sheets.spreadsheets().values().get(spreadsheetId, "'Trash'!A:Z").execute().getValues()
        } catch (e: Exception) {
            null
        } ?: return 0

        if (rawValues.size <= 1) return 0
        val rows = rawValues.drop(1)
        var count = 0
        rows.forEach { row ->
            if (row.size < 3) return@forEach
            val summary = row.getOrNull(0)?.toString()?.trim() ?: ""
            val tableName = row.getOrNull(1)?.toString()?.trim() ?: ""
            val serverId = row.getOrNull(2)?.toString()?.trim() ?: ""
            val timestamp = row.getOrNull(3)?.toString()?.trim()?.toLongOrNull() ?: System.currentTimeMillis()
            val contentJson = row.getOrNull(4)?.toString() ?: ""

            if (serverId.isEmpty() || tableName.isEmpty()) return@forEach

            val existingTombstone = tombstoneDao.getTombstoneByServerId(serverId)
            if (existingTombstone == null) {
                tombstoneDao.insertTombstone(
                    Tombstone(
                        tableName = tableName,
                        originalServerId = serverId,
                        summary = summary,
                        contentJson = contentJson,
                        timestamp = timestamp,
                        syncStatus = 0
                    )
                )
            }

            // Delete from local DB if still present and if the deletion is NEWER than local state
            if (tableName == "transactions") {
                val localTx = transactionDao.getTransactionByServerId(serverId)
                if (localTx != null) {
                    // Safety check: Only delete if the cloud deletion happened AFTER our local last update
                    if (timestamp >= localTx.lastUpdated) {
                        val reverseAmount = if (localTx.type == TransactionType.CREDIT) localTx.amount else -localTx.amount
                        customerDao.updateBalance(localTx.customerId, reverseAmount, System.currentTimeMillis())
                        transactionDao.deleteTransaction(localTx)
                        count++
                    } else {
                        Log.i("CloudSync", "Ignoring cloud deletion for $serverId because local record is newer (Restored).")
                    }
                }
            } else if (tableName == "customers") {
                val localCust = customerDao.getCustomerByServerId(serverId)
                if (localCust != null) {
                    // Safety check: Only delete if the cloud deletion happened AFTER our local last update
                    if (timestamp >= localCust.lastUpdated) {
                        customerDao.deleteCustomer(localCust)
                        count++
                    } else {
                        Log.i("CloudSync", "Ignoring cloud deletion for $serverId because local record is newer (Restored).")
                    }
                }
            }
        }
        return count
    }

    suspend fun inviteCollaborator(email: String) = withContext(Dispatchers.IO) {
        val emailAddr = authManager.userEmail.value ?: return@withContext
        val drive = getDriveService(emailAddr)
        val targetSheetId = settingsRepository.getSpreadsheetId() ?: FIXED_SPREADSHEET_ID
        GoogleDriveHelper.shareWithUser(drive, targetSheetId, email)

        settingsRepository.getDriveFolderId()?.let { folderId ->
            try {
                GoogleDriveHelper.shareWithUser(drive, folderId, email)
            } catch (e: Exception) {
                Log.w("CloudSync", "Folder share error: ${e.message}")
            }
        }
    }

    private val premadeEmails = setOf("dipeshkataria3@gmail.com", "pk300pankaj@gmail.com")

    private fun resolveSpreadsheetId(sheets: Sheets, drive: Drive, email: String): String {
        val cleanEmail = email.trim().lowercase(Locale.ROOT)

        // RULE 1: Premade admin accounts (dipeshkataria3@gmail.com & pk300pankaj@gmail.com) connect to premade FIXED_SPREADSHEET_ID
        if (premadeEmails.contains(cleanEmail)) {
            try {
                sheets.spreadsheets().get(FIXED_SPREADSHEET_ID).execute()
                settingsRepository.saveSpreadsheetId(FIXED_SPREADSHEET_ID)
                Log.i("CloudSync", "Connected premade admin $cleanEmail to Master Spreadsheet $FIXED_SPREADSHEET_ID")
                return FIXED_SPREADSHEET_ID
            } catch (e: Exception) {
                Log.w("CloudSync", "Premade sheet access warning for $cleanEmail: ${e.message}")
                return FIXED_SPREADSHEET_ID
            }
        }

        // RULE 2: Check if user has a saved spreadsheet ID for THEIR account (e.g. joined via invite code or previously created)
        var savedId = settingsRepository.getSpreadsheetId()
        if (!savedId.isNullOrEmpty() && savedId != FIXED_SPREADSHEET_ID) {
            try {
                sheets.spreadsheets().get(savedId).execute()
                Log.i("CloudSync", "Using user-specific saved spreadsheet ID $savedId for $cleanEmail")
                return savedId
            } catch (e: Exception) {
                Log.w("CloudSync", "Saved spreadsheet ID $savedId inaccessible for $cleanEmail. Re-resolving...")
                savedId = null
            }
        }

        // RULE 3: Search user's own Google Drive for an existing spreadsheet named "Udaari Ledger - $cleanEmail"
        val sheetTitle = "Udaari Ledger - $cleanEmail"
        val existingId = GoogleDriveHelper.findFileByName(drive, sheetTitle, "application/vnd.google-apps.spreadsheet")
            ?: GoogleDriveHelper.findFileByName(drive, "Udaari Ledger Master", "application/vnd.google-apps.spreadsheet")

        if (existingId != null && existingId != FIXED_SPREADSHEET_ID) {
            settingsRepository.saveSpreadsheetId(existingId)
            Log.i("CloudSync", "Found existing personal spreadsheet on Drive for $cleanEmail: $existingId")
            return existingId
        }

        // RULE 4: Create a NEW Google Spreadsheet in this user's Google Drive!
        val newId = GoogleDriveHelper.createSpreadsheet(drive, sheetTitle)
        GoogleSheetsHelper.setupSheets(sheets, newId)
        settingsRepository.saveSpreadsheetId(newId)
        Log.i("CloudSync", "Created NEW personal Google Spreadsheet on Drive for $cleanEmail: $newId")
        return newId
    }

    private fun resolveDriveFolderId(drive: Drive): String? {
        var folderId = settingsRepository.getDriveFolderId()
        if (!folderId.isNullOrEmpty()) {
            return folderId
        }
        return try {
            val existingFolderId = GoogleDriveHelper.findFileByName(drive, "Udaari Ledger Attachments", "application/vnd.google-apps.folder")
            if (existingFolderId != null) {
                settingsRepository.saveDriveFolderId(existingFolderId)
                existingFolderId
            } else {
                val newFolderId = GoogleDriveHelper.createFolder(drive, "Udaari Ledger Attachments")
                settingsRepository.saveDriveFolderId(newFolderId)
                newFolderId
            }
        } catch (e: Exception) {
            Log.w("CloudSync", "Drive folder resolution error: ${e.message}")
            null
        }
    }
}

package com.doccontrol.app

import android.Manifest
import android.app.AlarmManager
import android.app.DatePickerDialog
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.TimePickerDialog
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private const val OVERDUE_CHANNEL_ID = "overdue_alarm_channel_v1"
private const val REMINDER_CHANNEL_ID = "reminder_advance_channel_v2"

private const val ALARM_TYPE_OVERDUE = "OVERDUE"
private const val ALARM_TYPE_REMINDER_3D = "REMINDER_3D"
private const val ALARM_TYPE_REMINDER_1D = "REMINDER_1D"

private const val ONE_DAY_MS = 24L * 60 * 60 * 1000L
private const val THREE_DAYS_MS = 3L * ONE_DAY_MS

data class AttachedDoc(
    val id: Long,
    val name: String,
    val filePath: String,
    val mimeType: String
)

data class DocItem(
    val id: Long,
    val title: String,
    val note: String,
    val deadlineMillis: Long,
    val remind3Days: Boolean,
    val remind1Day: Boolean,
    val attachments: List<AttachedDoc>,
    val isCompleted: Boolean
)

object DocStorage {
    private fun dbFile(context: Context) = File(context.filesDir, "documents.json")

    fun attachmentsToJson(list: List<AttachedDoc>): JSONArray {
        val arr = JSONArray()
        list.forEach { a ->
            arr.put(JSONObject().apply {
                put("id", a.id)
                put("name", a.name)
                put("filePath", a.filePath)
                put("mimeType", a.mimeType)
            })
        }
        return arr
    }

    fun attachmentsFromJson(arr: JSONArray?): List<AttachedDoc> {
        if (arr == null) return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val path = o.optString("filePath", "")
            if (path.isBlank()) return@mapNotNull null
            AttachedDoc(
                id = o.optLong("id", System.nanoTime() + i),
                name = o.optString("name", File(path).name),
                filePath = path,
                mimeType = o.optString("mimeType", "*/*")
            )
        }
    }

    fun load(context: Context): List<DocItem> {
        val file = dbFile(context)
        if (!file.exists()) return emptyList()
        return try {
            val arr = JSONArray(file.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val parsedAttachments = attachmentsFromJson(o.optJSONArray("attachments")).toMutableList()

                // Поддержка старых записей с одиночным полем filePath
                val legacyPath = o.optString("filePath", "")
                if (parsedAttachments.isEmpty() && legacyPath.isNotBlank()) {
                    parsedAttachments.add(
                        AttachedDoc(
                            id = o.getLong("id") + 1L,
                            name = File(legacyPath).name,
                            filePath = legacyPath,
                            mimeType = o.optString("mimeType", "*/*").ifEmpty { "*/*" }
                        )
                    )
                }

                DocItem(
                    id = o.getLong("id"),
                    title = o.getString("title"),
                    note = o.optString("note", ""),
                    deadlineMillis = o.getLong("deadlineMillis"),
                    remind3Days = o.optBoolean("remind3Days", true),
                    remind1Day = o.optBoolean("remind1Day", true),
                    attachments = parsedAttachments,
                    isCompleted = o.optBoolean("isCompleted", false)
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun save(context: Context, list: List<DocItem>) {
        val arr = JSONArray()
        list.forEach { d ->
            arr.put(JSONObject().apply {
                put("id", d.id)
                put("title", d.title)
                put("note", d.note)
                put("deadlineMillis", d.deadlineMillis)
                put("remind3Days", d.remind3Days)
                put("remind1Day", d.remind1Day)
                put("attachments", attachmentsToJson(d.attachments))
                put("isCompleted", d.isCompleted)
            })
        }
        dbFile(context).writeText(arr.toString())
    }
}

object AlarmHelper {
    private val allTypes = listOf(ALARM_TYPE_REMINDER_3D, ALARM_TYPE_REMINDER_1D, ALARM_TYPE_OVERDUE)

    private fun requestCode(docId: Long, alarmType: String): Int {
        val base = (docId xor (docId ushr 32)).toInt() * 31
        return when (alarmType) {
            ALARM_TYPE_REMINDER_3D -> base + 1
            ALARM_TYPE_REMINDER_1D -> base + 2
            else -> base + 3
        }
    }

    fun ensureChannels(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        if (manager.getNotificationChannel(OVERDUE_CHANNEL_ID) == null) {
            val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val alarmAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val overdueChannel = NotificationChannel(
                OVERDUE_CHANNEL_ID,
                "Просрочка документов",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Звуковой сигнал при наступлении просрочки документа"
                setSound(alarmUri, alarmAttrs)
                enableVibration(true)
            }
            manager.createNotificationChannel(overdueChannel)
        }

        if (manager.getNotificationChannel(REMINDER_CHANNEL_ID) == null) {
            val notifUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val notifAttrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()

            val reminderChannel = NotificationChannel(
                REMINDER_CHANNEL_ID,
                "Предварительные напоминания (за 3 и 1 день)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = "Напоминания за 3 дня и за 1 день до контрольного срока"
                setSound(notifUri, notifAttrs)
                enableVibration(true)
            }
            manager.createNotificationChannel(reminderChannel)
        }
    }

    fun schedule(context: Context, doc: DocItem) {
        cancel(context, doc.id)
        if (doc.isCompleted) return

        val now = System.currentTimeMillis()

        // 1. Напоминание за 3 дня (если включено и время ещё не прошло)
        if (doc.remind3Days) {
            val trigger3d = doc.deadlineMillis - THREE_DAYS_MS
            if (trigger3d > now) {
                scheduleSingleAlarm(context, doc, trigger3d, ALARM_TYPE_REMINDER_3D)
            }
        }

        // 2. Напоминание за 1 день (если включено и время ещё не прошло)
        if (doc.remind1Day) {
            val trigger1d = doc.deadlineMillis - ONE_DAY_MS
            if (trigger1d > now) {
                scheduleSingleAlarm(context, doc, trigger1d, ALARM_TYPE_REMINDER_1D)
            }
        }

        // 3. Основной сигнал при наступлении просрочки
        val overdueAt = maxOf(doc.deadlineMillis, now + 1500L)
        scheduleSingleAlarm(context, doc, overdueAt, ALARM_TYPE_OVERDUE)
    }

    private fun scheduleSingleAlarm(
        context: Context,
        doc: DocItem,
        triggerAt: Long,
        alarmType: String
    ) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val intent = Intent(context, OverdueAlarmReceiver::class.java).apply {
            putExtra("doc_id", doc.id)
            putExtra("doc_title", doc.title)
            putExtra("deadline_millis", doc.deadlineMillis)
            putExtra("alarm_type", alarmType)
        }
        val pi = PendingIntent.getBroadcast(
            context,
            requestCode(doc.id, alarmType),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            alarmManager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        } catch (_: SecurityException) {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }
    }

    fun cancel(context: Context, docId: Long) {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        allTypes.forEach { type ->
            val reqCode = requestCode(docId, type)
            val intent = Intent(context, OverdueAlarmReceiver::class.java)
            val pi = PendingIntent.getBroadcast(
                context,
                reqCode,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            alarmManager.cancel(pi)
            nm.cancel(reqCode)
        }
    }

    fun showNotification(
        context: Context,
        docId: Long,
        title: String,
        deadlineMillis: Long,
        alarmType: String
    ) {
        ensureChannels(context)
        val reqCode = requestCode(docId, alarmType)
        val openIntent = Intent(context, MainActivity::class.java)
        val openPi = PendingIntent.getActivity(
            context,
            reqCode,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val dateStr = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault())
            .format(Date(deadlineMillis))

        val notification = when (alarmType) {
            ALARM_TYPE_REMINDER_3D -> {
                val notifUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                NotificationCompat.Builder(context, REMINDER_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_popup_reminder)
                    .setContentTitle("До срока осталось 3 дня")
                    .setContentText("$title (срок: $dateStr)")
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_REMINDER)
                    .setSound(notifUri)
                    .setAutoCancel(true)
                    .setContentIntent(openPi)
                    .build()
            }
            ALARM_TYPE_REMINDER_1D -> {
                val notifUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                NotificationCompat.Builder(context, REMINDER_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_popup_reminder)
                    .setContentTitle("Завтра истекает срок документа!")
                    .setContentText("$title (срок: $dateStr)")
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setCategory(NotificationCompat.CATEGORY_REMINDER)
                    .setSound(notifUri)
                    .setAutoCancel(true)
                    .setContentIntent(openPi)
                    .build()
            }
            else -> {
                val alarmUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                    ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                NotificationCompat.Builder(context, OVERDUE_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_dialog_alert)
                    .setContentTitle("Просрочен документ!")
                    .setContentText("$title (срок истёк: $dateStr)")
                    .setPriority(NotificationCompat.PRIORITY_MAX)
                    .setCategory(NotificationCompat.CATEGORY_ALARM)
                    .setSound(alarmUri)
                    .setAutoCancel(true)
                    .setContentIntent(openPi)
                    .build()
            }
        }

        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(reqCode, notification)
    }
}

class OverdueAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) {
            DocStorage.load(context).filter { !it.isCompleted }.forEach {
                AlarmHelper.schedule(context, it)
            }
            return
        }
        val docId = intent.getLongExtra("doc_id", -1L)
        val title = intent.getStringExtra("doc_title") ?: "Контрольный документ"
        val deadlineMillis = intent.getLongExtra("deadline_millis", System.currentTimeMillis())
        val alarmType = intent.getStringExtra("alarm_type") ?: ALARM_TYPE_OVERDUE

        val doc = DocStorage.load(context).find { it.id == docId }
        if (doc != null && !doc.isCompleted) {
            AlarmHelper.showNotification(context, docId, doc.title, doc.deadlineMillis, alarmType)
        } else if (doc == null && docId == -1L) {
            AlarmHelper.showNotification(context, docId, title, deadlineMillis, alarmType)
        }
    }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AlarmHelper.ensureChannels(this)
        setContent {
            MaterialTheme {
                DocControlScreen()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DocControlScreen() {
    val context = LocalContext.current
    var docs by remember { mutableStateOf(DocStorage.load(context)) }
    var filterOverdueOnly by remember { mutableStateOf(false) }
    var showCreateDialog by remember { mutableStateOf(false) }
    var editingDoc by remember { mutableStateOf<DocItem?>(null) }
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    fun updateDocs(newList: List<DocItem>) {
        docs = newList.sortedWith(compareBy<DocItem> { it.isCompleted }.thenBy { it.deadlineMillis })
        DocStorage.save(context, docs)
        nowMillis = System.currentTimeMillis()
    }

    val displayed = if (filterOverdueOnly) {
        docs.filter { !it.isCompleted && it.deadlineMillis < nowMillis }
    } else {
        docs
    }

    Scaffold(
        topBar = {
            TopAppBar(title = { Text("Контроль сроков документов") })
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(onClick = { showCreateDialog = true }) {
                Text("+ Документ")
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .padding(horizontal = 12.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = !filterOverdueOnly,
                    onClick = { filterOverdueOnly = false; nowMillis = System.currentTimeMillis() },
                    label = { Text("Все (${docs.size})") }
                )
                val overdueCount = docs.count { !it.isCompleted && it.deadlineMillis < nowMillis }
                FilterChip(
                    selected = filterOverdueOnly,
                    onClick = { filterOverdueOnly = true; nowMillis = System.currentTimeMillis() },
                    label = { Text("Просроченные ($overdueCount)") }
                )
            }

            if (displayed.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("Список пуст. Нажмите «+ Документ».")
                }
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(bottom = 88.dp)
                ) {
                    items(displayed, key = { it.id }) { doc ->
                        DocCard(
                            doc = doc,
                            nowMillis = nowMillis,
                            onEdit = { editingDoc = doc },
                            onToggleDone = {
                                val updated = doc.copy(isCompleted = !doc.isCompleted)
                                if (updated.isCompleted) AlarmHelper.cancel(context, updated.id)
                                else AlarmHelper.schedule(context, updated)
                                updateDocs(docs.map { if (it.id == doc.id) updated else it })
                            },
                            onDelete = {
                                AlarmHelper.cancel(context, doc.id)
                                doc.attachments.forEach { File(it.filePath).delete() }
                                updateDocs(docs.filterNot { it.id == doc.id })
                            },
                            onOpenAttachment = { att -> openAttachment(context, att) }
                        )
                    }
                }
            }
        }
    }

    if (showCreateDialog) {
        DocEditorDialog(
            initialDoc = null,
            onDismiss = { showCreateDialog = false },
            onSave = { newDoc ->
                AlarmHelper.schedule(context, newDoc)
                updateDocs(docs + newDoc)
                showCreateDialog = false
            }
        )
    }

    editingDoc?.let { targetDoc ->
        DocEditorDialog(
            initialDoc = targetDoc,
            onDismiss = { editingDoc = null },
            onSave = { updatedDoc ->
                AlarmHelper.schedule(context, updatedDoc)
                updateDocs(docs.map { if (it.id == updatedDoc.id) updatedDoc else it })
                editingDoc = null
            }
        )
    }
}

@Composable
fun DocCard(
    doc: DocItem,
    nowMillis: Long,
    onEdit: () -> Unit,
    onToggleDone: () -> Unit,
    onDelete: () -> Unit,
    onOpenAttachment: (AttachedDoc) -> Unit
) {
    val timeLeft = doc.deadlineMillis - nowMillis
    val isOverdue = !doc.isCompleted && timeLeft < 0
    val isLess1d = !doc.isCompleted && timeLeft in 0..ONE_DAY_MS
    val isLess3d = !doc.isCompleted && timeLeft in (ONE_DAY_MS + 1)..THREE_DAYS_MS

    val statusColor = when {
        doc.isCompleted -> Color(0xFF2E7D32)
        isOverdue -> Color(0xFFC62828)
        isLess1d -> Color(0xFFD84315)
        isLess3d -> Color(0xFFEF6C00)
        else -> Color(0xFF1565C0)
    }
    val statusText = when {
        doc.isCompleted -> "Исполнено"
        isOverdue -> "ПРОСРОЧЕНО"
        isLess1d -> "Срок < 1 дн."
        isLess3d -> "Срок < 3 дн."
        else -> "В работе"
    }
    val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }

    val activeReminders = buildList {
        if (doc.remind3Days) add("за 3 дн.")
        if (doc.remind1Day) add("за 1 дн.")
        add("при просрочке")
    }.joinToString(", ")

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onEdit() }
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = doc.title,
                    fontWeight = FontWeight.Bold,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                Spacer(Modifier.width(8.dp))
                Text(statusText, color = statusColor, fontWeight = FontWeight.Bold)
            }

            if (doc.note.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(doc.note, style = MaterialTheme.typography.bodyMedium)
            }

            Spacer(Modifier.height(6.dp))
            Text(
                text = "Контрольный срок: ${dateFmt.format(Date(doc.deadlineMillis))}",
                fontWeight = FontWeight.Medium
            )
            if (!doc.isCompleted) {
                Text(
                    text = "Оповещения: $activeReminders",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.Gray
                )
            }

            val existingAttachments = remember(doc.attachments) {
                doc.attachments.filter { File(it.filePath).exists() }
            }

            if (existingAttachments.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                val firstImage = existingAttachments.firstOrNull { it.mimeType.startsWith("image/") }
                if (firstImage != null) {
                    val bitmap = remember(firstImage.filePath) {
                        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                        BitmapFactory.decodeFile(firstImage.filePath, opts)
                    }
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = firstImage.name,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(130.dp)
                                .clickable { onOpenAttachment(firstImage) },
                            contentScale = ContentScale.Crop
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                }

                Text(
                    text = "Вложения и связанные документы (${existingAttachments.size}):",
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.DarkGray
                )
                existingAttachments.forEach { att ->
                    TextButton(
                        onClick = { onOpenAttachment(att) },
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = "📎 ${att.name}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                }
            }

            HorizontalDivider(modifier = Modifier.padding(top = 6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onEdit) {
                    Text("Редактировать")
                }
                Row {
                    TextButton(onClick = onToggleDone) {
                        Text(if (doc.isCompleted) "В работу" else "Исполнено")
                    }
                    TextButton(onClick = onDelete) {
                        Text("Удалить", color = Color(0xFFC62828))
                    }
                }
            }
        }
    }
}

@Composable
fun DocEditorDialog(
    initialDoc: DocItem?,
    onDismiss: () -> Unit,
    onSave: (DocItem) -> Unit
) {
    val context = LocalContext.current
    val isEditMode = initialDoc != null

    var title by rememberSaveable { mutableStateOf(initialDoc?.title ?: "") }
    var note by rememberSaveable { mutableStateOf(initialDoc?.note ?: "") }
    var deadlineMillis by rememberSaveable {
        mutableStateOf(initialDoc?.deadlineMillis ?: (System.currentTimeMillis() + 5 * ONE_DAY_MS))
    }
    var remind3Days by rememberSaveable { mutableStateOf(initialDoc?.remind3Days ?: true) }
    var remind1Day by rememberSaveable { mutableStateOf(initialDoc?.remind1Day ?: true) }

    var attachmentsJson by rememberSaveable {
        mutableStateOf(
            DocStorage.attachmentsToJson(initialDoc?.attachments ?: emptyList()).toString()
        )
    }
    val attachments = remember(attachmentsJson) {
        DocStorage.attachmentsFromJson(JSONArray(attachmentsJson))
    }

    fun updateAttachments(newList: List<AttachedDoc>) {
        attachmentsJson = DocStorage.attachmentsToJson(newList).toString()
    }

    var tempCameraPath by rememberSaveable { mutableStateOf<String?>(null) }
    var tempCameraName by rememberSaveable { mutableStateOf<String?>(null) }

    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val path = tempCameraPath
        if (ok && path != null) {
            val added = AttachedDoc(
                id = System.nanoTime(),
                name = tempCameraName ?: File(path).name,
                filePath = path,
                mimeType = "image/jpeg"
            )
            updateAttachments(attachments + added)
        } else if (path != null) {
            File(path).delete()
        }
    }

    val filesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            val newlyAdded = uris.mapNotNull { uri -> copyUriToInternalStorage(context, uri) }
            updateAttachments(attachments + newlyAdded)
        }
    }

    val initialPaths = remember(initialDoc) {
        initialDoc?.attachments?.map { it.filePath }?.toSet() ?: emptySet()
    }

    fun handleCancel() {
        // Удаляем только те файлы, которые были добавлены в этом сеансе, но не сохранены
        attachments.forEach { att ->
            if (att.filePath !in initialPaths) {
                File(att.filePath).delete()
            }
        }
        onDismiss()
    }

    fun handleSave() {
        val currentPaths = attachments.map { it.filePath }.toSet()
        // Удаляем старые файлы, которые пользователь открепил при редактировании
        initialPaths.forEach { oldPath ->
            if (oldPath !in currentPaths) {
                File(oldPath).delete()
            }
        }
        onSave(
            DocItem(
                id = initialDoc?.id ?: System.currentTimeMillis(),
                title = title.trim(),
                note = note.trim(),
                deadlineMillis = deadlineMillis,
                remind3Days = remind3Days,
                remind1Day = remind1Day,
                attachments = attachments,
                isCompleted = initialDoc?.isCompleted ?: false
            )
        )
    }

    val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }

    AlertDialog(
        onDismissRequest = { handleCancel() },
        title = {
            Text(if (isEditMode) "Редактирование документа" else "Новый документ")
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("Номер / название документа *") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = { note = it },
                    label = { Text("Описание / ответственный / комментарий") },
                    modifier = Modifier.fillMaxWidth()
                )

                Text(
                    text = "Контрольный срок исполнения:",
                    style = MaterialTheme.typography.labelLarge
                )
                OutlinedButton(
                    onClick = {
                        val cal = Calendar.getInstance().apply { timeInMillis = deadlineMillis }
                        DatePickerDialog(
                            context,
                            { _, y, m, d ->
                                TimePickerDialog(
                                    context,
                                    { _, h, min ->
                                        cal.set(y, m, d, h, min, 0)
                                        deadlineMillis = cal.timeInMillis
                                    },
                                    cal.get(Calendar.HOUR_OF_DAY),
                                    cal.get(Calendar.MINUTE),
                                    true
                                ).show()
                            },
                            cal.get(Calendar.YEAR),
                            cal.get(Calendar.MONTH),
                            cal.get(Calendar.DAY_OF_MONTH)
                        ).show()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("📅 ${dateFmt.format(Date(deadlineMillis))} (изменить)")
                }

                // Быстрый перенос контрольного срока
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedButton(
                        onClick = { deadlineMillis += ONE_DAY_MS },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                    ) { Text("+1 дн.") }
                    OutlinedButton(
                        onClick = { deadlineMillis += THREE_DAYS_MS },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                    ) { Text("+3 дн.") }
                    OutlinedButton(
                        onClick = { deadlineMillis += 7L * ONE_DAY_MS },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 4.dp)
                    ) { Text("+7 дн.") }
                }

                HorizontalDivider()
                Text(
                    text = "Предварительные звуковые напоминания:",
                    style = MaterialTheme.typography.labelLarge
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { remind3Days = !remind3Days }
                ) {
                    Checkbox(
                        checked = remind3Days,
                        onCheckedChange = { remind3Days = it }
                    )
                    Column {
                        Text("За 3 дня до срока")
                        if (remind3Days) {
                            val t3 = deadlineMillis - THREE_DAYS_MS
                            Text(
                                text = if (t3 > System.currentTimeMillis())
                                    "Сработает: ${dateFmt.format(Date(t3))}"
                                else "Менее 3 дней до срока (уже прошло)",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.Gray
                            )
                        }
                    }
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { remind1Day = !remind1Day }
                ) {
                    Checkbox(
                        checked = remind1Day,
                        onCheckedChange = { remind1Day = it }
                    )
                    Column {
                        Text("За 1 день до срока")
                        if (remind1Day) {
                            val t1 = deadlineMillis - ONE_DAY_MS
                            Text(
                                text = if (t1 > System.currentTimeMillis())
                                    "Сработает: ${dateFmt.format(Date(t1))}"
                                else "Менее 1 дня до срока (уже прошло)",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color.Gray
                            )
                        }
                    }
                }

                HorizontalDivider()
                Text(
                    text = "Сканы и связанные документы (${attachments.size}):",
                    style = MaterialTheme.typography.labelLarge
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            val scansDir = File(context.filesDir, "scans").apply { mkdirs() }
                            val stamp = SimpleDateFormat("ddMMyy_HHmmss", Locale.getDefault()).format(Date())
                            val displayName = "Скан_$stamp.jpg"
                            val photoFile = File(scansDir, "photo_${System.currentTimeMillis()}.jpg")
                            tempCameraPath = photoFile.absolutePath
                            tempCameraName = displayName
                            val uri = FileProvider.getUriForFile(
                                context,
                                "${context.packageName}.fileprovider",
                                photoFile
                            )
                            cameraLauncher.launch(uri)
                        },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("+ Камера")
                    }
                    OutlinedButton(
                        onClick = { filesLauncher.launch(arrayOf("*/*")) },
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("+ Файлы")
                    }
                }

                attachments.forEach { att ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "📎 ${att.name}",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier
                                .weight(1f)
                                .clickable { openAttachment(context, att) }
                        )
                        TextButton(
                            onClick = {
                                if (att.filePath !in initialPaths) {
                                    File(att.filePath).delete()
                                }
                                updateAttachments(attachments.filterNot { it.id == att.id })
                            }
                        ) {
                            Text("✕", color = Color(0xFFC62828), fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = title.isNotBlank(),
                onClick = { handleSave() }
            ) {
                Text("Сохранить")
            }
        },
        dismissButton = {
            TextButton(onClick = { handleCancel() }) {
                Text("Отмена")
            }
        }
    )
}

private fun copyUriToInternalStorage(context: Context, uri: Uri): AttachedDoc? {
    return try {
        val resolver = context.contentResolver
        val mime = resolver.getType(uri) ?: "application/octet-stream"

        var originalName: String? = null
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) originalName = cursor.getString(idx)
            }
        }

        val extFromName = originalName?.substringAfterLast('.', "")?.ifEmpty { null }
        val ext = extFromName
            ?: MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
            ?: "bin"

        val scansDir = File(context.filesDir, "scans").apply { mkdirs() }
        val dest = File(scansDir, "doc_${System.currentTimeMillis()}_${System.nanoTime() % 10000}.$ext")

        resolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { output -> input.copyTo(output) }
        } ?: return null

        AttachedDoc(
            id = System.nanoTime(),
            name = originalName?.takeIf { it.isNotBlank() } ?: dest.name,
            filePath = dest.absolutePath,
            mimeType = mime
        )
    } catch (_: Exception) {
        null
    }
}

private fun openAttachment(context: Context, att: AttachedDoc) {
    val file = File(att.filePath)
    if (!file.exists()) {
        Toast.makeText(context, "Файл не найден", Toast.LENGTH_SHORT).show()
        return
    }
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, att.mimeType.ifBlank { "*/*" })
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    try {
        context.startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        Toast.makeText(context, "На телефоне нет приложения для открытия этого файла", Toast.LENGTH_SHORT).show()
    }
}

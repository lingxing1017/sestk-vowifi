package com.furwolf.openvowifi.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.furwolf.openvowifi.ike.Socks5ProxyConfig
import com.furwolf.openvowifi.sim.OmapiSlotSelector
import com.furwolf.openvowifi.sim.UsimClientFactory

data class SmsMessageEntity(
    val id: Long,
    val peer: String,
    val isOutgoing: Boolean,
    val body: String,
    val timestampMs: Long,
    val status: String, // RECEIVED, SENDING, ACCEPTED, DELIVERED, FAILED
    val rpMr: Int,
    val isRead: Boolean,
    val failReason: String = ""
)

data class ConversationSummary(
    val peer: String,
    val lastBody: String,
    val lastTimestampMs: Long,
    val lastIsOutgoing: Boolean,
    val unreadCount: Int,
    val totalCount: Int,
    val lastStatus: String = ""
)

data class VoWiFiConfig(
    val epdgOverride: String = "",
    val apn: String = "ims",
    val naiOverride: String = "",
    val smscOverride: String = "",
    val usimAidOverride: String = "",
    val isimAidOverride: String = "",
    val readerMode: String = UsimClientFactory.READER_MODE_OMAPI,
    val preferredSimReader: String = "",
    val socks5Enabled: Boolean = false,
    val socks5Host: String = "",
    val socks5Port: String = "",
    val socks5Username: String = "",
    val socks5Password: String = "",
    val socks5RemoteDns: Boolean = false,
    val lastEnvelopePlmn: String = ""
) {
    fun toSocks5ProxyConfig(): Socks5ProxyConfig {
        val rawPort = socks5Port.trim()
        val parsedPort = if (rawPort.isEmpty()) Socks5ProxyConfig.DEFAULT_PORT else (rawPort.toIntOrNull() ?: -1)
        return Socks5ProxyConfig(
            enabled = socks5Enabled,
            host = socks5Host,
            port = parsedPort,
            username = socks5Username,
            password = socks5Password,
            remoteDns = socks5RemoteDns
        )
    }
}

/**
 * 原生 SQLite 本地短信数据库 + SharedPreferences 参数持久化（零第三方依赖）
 */
class SmsRepository private constructor(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    DB_NAME,
    null,
    DB_VERSION
) {
    private val prefs = context.applicationContext.getSharedPreferences("vowifi_sms_prefs", Context.MODE_PRIVATE)
    @Volatile private var cachedUnreadCount: Int = 0

    init {
        setWriteAheadLoggingEnabled(true)
    }

    companion object {
        private const val DB_NAME = "vowifi_sms.db"
        private const val DB_VERSION = 2
        private const val TABLE_SMS = "sms_messages"

        @Volatile private var instance: SmsRepository? = null

        fun getInstance(context: Context): SmsRepository =
            instance ?: synchronized(this) {
                instance ?: SmsRepository(context.applicationContext).also { instance = it }
            }

        const val STATUS_RECEIVED = "RECEIVED"
        const val STATUS_SENDING = "SENDING"
        const val STATUS_ACCEPTED = "ACCEPTED"
        const val STATUS_DELIVERED = "DELIVERED"
        const val STATUS_FAILED = "FAILED"

        fun formatRpErrorCause(cause: Int): String {
            val detail = when (cause) {
                1 -> "号码未分配"
                8 -> "运营商禁止发送"
                10 -> "呼叫/短信被拦截"
                21 -> "SMSC 拒绝"
                27 -> "目标不可达"
                28 -> "未识别用户"
                29 -> "业务被拒绝"
                30 -> "未知用户"
                38 -> "网络故障"
                41 -> "网络临时故障"
                42 -> "网络拥塞"
                47 -> "资源不可用"
                69 -> "请求业务未开通"
                96, 97, 98, 99 -> "短信格式或协议异常"
                111 -> "协议错误"
                else -> ""
            }
            return if (detail.isNotEmpty()) "RP-ERROR $cause（$detail）" else "RP-ERROR $cause"
        }

        fun normalizePeer(raw: String): String {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return "未知号码"
            // 纯号码去掉空格和横杠，保留字母发件人原样（如 "Vodafone UK"）
            return if (trimmed.all { it.isDigit() || it == '+' || it == '-' || it == ' ' }) {
                trimmed.replace(" ", "").replace("-", "")
            } else {
                trimmed
            }
        }
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE $TABLE_SMS (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                peer TEXT NOT NULL,
                is_outgoing INTEGER NOT NULL,
                body TEXT NOT NULL,
                timestamp_ms INTEGER NOT NULL,
                status TEXT NOT NULL,
                rp_mr INTEGER NOT NULL DEFAULT -1,
                is_read INTEGER NOT NULL DEFAULT 1,
                fail_reason TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_sms_peer_time ON $TABLE_SMS(peer, timestamp_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE $TABLE_SMS ADD COLUMN fail_reason TEXT NOT NULL DEFAULT ''")
        }
    }

    @Synchronized
    fun insertIncoming(rawPeer: String, body: String, timestampMs: Long = System.currentTimeMillis()): Long {
        val peer = normalizePeer(rawPeer)
        val cv = ContentValues().apply {
            put("peer", peer)
            put("is_outgoing", 0)
            put("body", body)
            put("timestamp_ms", timestampMs)
            put("status", STATUS_RECEIVED)
            put("rp_mr", -1)
            put("is_read", 0)
            put("fail_reason", "")
        }
        val rowId = writableDatabase.insert(TABLE_SMS, null, cv)
        if (rowId >= 0L) refreshUnreadCacheLocked()
        return rowId
    }

    @Synchronized
    fun insertOutgoing(rawPeer: String, body: String, timestampMs: Long = System.currentTimeMillis()): Long {
        val peer = normalizePeer(rawPeer)
        val cv = ContentValues().apply {
            put("peer", peer)
            put("is_outgoing", 1)
            put("body", body)
            put("timestamp_ms", timestampMs)
            put("status", STATUS_SENDING)
            put("rp_mr", -1)
            put("is_read", 1)
            put("fail_reason", "")
        }
        return writableDatabase.insert(TABLE_SMS, null, cv)
    }

    @Synchronized
    fun markOutgoingResending(id: Long, timestampMs: Long = System.currentTimeMillis()): Boolean {
        val cv = ContentValues().apply {
            put("status", STATUS_SENDING)
            put("rp_mr", -1)
            put("fail_reason", "")
            put("timestamp_ms", timestampMs)
        }
        return writableDatabase.update(TABLE_SMS, cv, "id = ? AND is_outgoing = 1", arrayOf(id.toString())) > 0
    }

    @Synchronized
    fun updateOutgoingSubmitted(id: Long, rpMr: Int, accepted: Boolean, failReason: String = "") {
        val cv = ContentValues().apply {
            put("rp_mr", rpMr)
            put("status", if (accepted) STATUS_ACCEPTED else STATUS_FAILED)
            put("fail_reason", if (accepted) "" else failReason.trim())
        }
        writableDatabase.update(TABLE_SMS, cv, "id = ?", arrayOf(id.toString()))
    }

    @Synchronized
    fun updateDeliveryByRpMr(rpMr: Int, delivered: Boolean, failReason: String = "") {
        // 找到最近一条匹配 rp_mr 的已提交发信并更新状态
        val db = writableDatabase
        val cursor = db.rawQuery(
            "SELECT id FROM $TABLE_SMS WHERE is_outgoing = 1 AND rp_mr = ? ORDER BY id DESC LIMIT 1",
            arrayOf(rpMr.toString())
        )
        var targetId: Long? = null
        cursor.use {
            if (it.moveToFirst()) targetId = it.getLong(0)
        }
        if (targetId != null) {
            val cv = ContentValues().apply {
                put("status", if (delivered) STATUS_DELIVERED else STATUS_FAILED)
                put("fail_reason", if (delivered) "" else failReason.trim())
            }
            db.update(TABLE_SMS, cv, "id = ?", arrayOf(targetId.toString()))
        }
    }

    @Synchronized
    fun getConversations(): List<ConversationSummary> {
        val db = readableDatabase
        val list = mutableListOf<ConversationSummary>()
        val sql = """
            SELECT
                m.peer,
                m.body,
                m.timestamp_ms,
                m.is_outgoing,
                (SELECT COUNT(*) FROM $TABLE_SMS u WHERE u.peer = m.peer AND u.is_read = 0) AS unread_cnt,
                (SELECT COUNT(*) FROM $TABLE_SMS t WHERE t.peer = m.peer) AS total_cnt,
                m.status
            FROM $TABLE_SMS m
            INNER JOIN (
                SELECT peer, MAX(id) AS max_id
                FROM $TABLE_SMS
                GROUP BY peer
            ) latest ON m.id = latest.max_id
            ORDER BY m.timestamp_ms DESC, m.id DESC
        """.trimIndent()
        db.rawQuery(sql, null).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ConversationSummary(
                        peer = c.getString(0),
                        lastBody = c.getString(1),
                        lastTimestampMs = c.getLong(2),
                        lastIsOutgoing = c.getInt(3) == 1,
                        unreadCount = c.getInt(4),
                        totalCount = c.getInt(5),
                        lastStatus = c.getString(6)
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun getMessages(rawPeer: String): List<SmsMessageEntity> {
        val peer = normalizePeer(rawPeer)
        val list = mutableListOf<SmsMessageEntity>()
        readableDatabase.rawQuery(
            "SELECT id, peer, is_outgoing, body, timestamp_ms, status, rp_mr, is_read, fail_reason FROM $TABLE_SMS WHERE peer = ? ORDER BY timestamp_ms ASC, id ASC",
            arrayOf(peer)
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    SmsMessageEntity(
                        id = c.getLong(0),
                        peer = c.getString(1),
                        isOutgoing = c.getInt(2) == 1,
                        body = c.getString(3),
                        timestampMs = c.getLong(4),
                        status = c.getString(5),
                        rpMr = c.getInt(6),
                        isRead = c.getInt(7) == 1,
                        failReason = c.getString(8) ?: ""
                    )
                )
            }
        }
        return list
    }

    @Synchronized
    fun markConversationRead(rawPeer: String) {
        val peer = normalizePeer(rawPeer)
        val cv = ContentValues().apply { put("is_read", 1) }
        writableDatabase.update(TABLE_SMS, cv, "peer = ? AND is_read = 0", arrayOf(peer))
        refreshUnreadCacheLocked()
    }

    fun getCachedUnreadCount(): Int = cachedUnreadCount

    @Synchronized
    fun getTotalUnreadCount(): Int = refreshUnreadCacheLocked()

    @Synchronized
    fun deleteConversation(rawPeer: String) {
        val peer = normalizePeer(rawPeer)
        writableDatabase.delete(TABLE_SMS, "peer = ?", arrayOf(peer))
        refreshUnreadCacheLocked()
    }

    private fun refreshUnreadCacheLocked(): Int {
        val count = readableDatabase.rawQuery("SELECT COUNT(*) FROM $TABLE_SMS WHERE is_read = 0", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }
        cachedUnreadCount = count
        return count
    }

    fun loadConfig(): VoWiFiConfig = VoWiFiConfig(
        epdgOverride = prefs.getString("epdg_override", "") ?: "",
        apn = prefs.getString("apn", "ims") ?: "ims",
        naiOverride = prefs.getString("nai_override", "") ?: "",
        smscOverride = prefs.getString("smsc_override", "") ?: "",
        usimAidOverride = prefs.getString("usim_aid_override", "") ?: "",
        isimAidOverride = prefs.getString("isim_aid_override", "") ?: "",
        readerMode = UsimClientFactory.normalizeReaderMode(prefs.getString("reader_mode", UsimClientFactory.READER_MODE_OMAPI)),
        preferredSimReader = OmapiSlotSelector.normalizeReaderName(prefs.getString("preferred_sim_reader", "")),
        socks5Enabled = prefs.getBoolean("socks5_enabled", false),
        socks5Host = prefs.getString("socks5_host", "") ?: "",
        socks5Port = prefs.getString("socks5_port", "") ?: "",
        socks5Username = prefs.getString("socks5_username", "") ?: "",
        socks5Password = prefs.getString("socks5_password", "") ?: "",
        socks5RemoteDns = prefs.getBoolean("socks5_remote_dns", false),
        lastEnvelopePlmn = prefs.getString("last_envelope_plmn", "") ?: ""
    )

    fun saveConfig(cfg: VoWiFiConfig) {
        prefs.edit()
            .putString("epdg_override", cfg.epdgOverride.trim())
            .putString("apn", cfg.apn.trim().ifEmpty { "ims" })
            .putString("nai_override", cfg.naiOverride.trim())
            .putString("smsc_override", cfg.smscOverride.trim())
            .putString("usim_aid_override", cfg.usimAidOverride.trim())
            .putString("isim_aid_override", cfg.isimAidOverride.trim())
            .putString("reader_mode", UsimClientFactory.normalizeReaderMode(cfg.readerMode))
            .putString("preferred_sim_reader", OmapiSlotSelector.normalizeReaderName(cfg.preferredSimReader))
            .putBoolean("socks5_enabled", cfg.socks5Enabled)
            .putString("socks5_host", Socks5ProxyConfig.normalizeHost(cfg.socks5Host))
            .putString("socks5_port", cfg.socks5Port.trim())
            .putString("socks5_username", cfg.socks5Username)
            .putString("socks5_password", cfg.socks5Password)
            .putBoolean("socks5_remote_dns", cfg.socks5RemoteDns)
            .putString("last_envelope_plmn", cfg.lastEnvelopePlmn.filter { it in '0'..'9' }.take(6))
            .apply()
    }
}

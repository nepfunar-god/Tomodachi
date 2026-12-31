package ai.skydive.agent.capabilities

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.Settings
import ai.skydive.agent.agent.PhoneAgentBackend
import ai.skydive.agent.core.AgentPrefs
import ai.skydive.agent.service.McpState
import ai.skydive.agent.vision.ScreenShareSessionHub
import ai.skydive.agent.voice.ReflexResult
import ai.skydive.agent.voice.VoiceAssistantEngine
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.text.DecimalFormat
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Ultra-fast (<30 ms), 100% offline Nepali + Romanized Nepali reflex brain and
 * Zero-Accessibility instant Android intent launcher (Currency, Math/VAT, Maps,
 * Calendar, WhatsApp direct number draft, Dialer pre-fill, Settings panels, Privacy Shield).
 */
object NepaliAndFastActionsEngine {

    val NEPALI_STOP_PHRASES: Set<String> = setOf(
        "ruka", "rok", "roka", "banda gara", "chup laga", "bolna banda gara",
        "tomodachi ruka", "tomodachi banda gara",
        "रुक", "रोक", "बन्द गर", "चुप लाग", "बोल्न बन्द गर"
    )

    val NEPALI_RESUME_PHRASES: Set<String> = setOf(
        "suru gara", "feri suru gara", "ferि suru gara", "chalauna thala", "aaghi badha",
        "सुरु गर", "अगाडि बढ"
    )

    private val NEPAL_APP_ALIASES: Map<String, Pair<String, String>> = linkedMapOf(
        "esewa" to ("com.f1soft.esewa" to "eSewa"),
        "e sewa" to ("com.f1soft.esewa" to "eSewa"),
        "e-sewa" to ("com.f1soft.esewa" to "eSewa"),
        "इसेवा" to ("com.f1soft.esewa" to "eSewa"),
        "khalti" to ("com.khalti" to "Khalti"),
        "खल्ती" to ("com.khalti" to "Khalti"),
        "viber" to ("com.viber.voip" to "Viber"),
        "भाइबर" to ("com.viber.voip" to "Viber"),
        "hamro patro" to ("com.hamropatro" to "Hamro Patro"),
        "हाम्रो पात्रो" to ("com.hamropatro" to "Hamro Patro"),
        "pathao" to ("com.pathao.user" to "Pathao"),
        "पठाओ" to ("com.pathao.user" to "Pathao"),
        "daraz" to ("com.daraz.android" to "Daraz"),
        "दराज" to ("com.daraz.android" to "Daraz"),
        "google maps" to ("com.google.android.apps.maps" to "Google Maps"),
        "maps" to ("com.google.android.apps.maps" to "Google Maps"),
        "whatsapp business" to ("com.whatsapp.w4b" to "WhatsApp Business"),
        "whatsapp" to ("com.whatsapp" to "WhatsApp"),
        "youtube music" to ("com.google.android.apps.youtube.music" to "YouTube Music"),
        "youtube" to ("com.google.android.youtube" to "YouTube"),
        "instagram lite" to ("com.instagram.lite" to "Instagram Lite"),
        "insta lite" to ("com.instagram.lite" to "Instagram Lite"),
        "instagram" to ("com.instagram.android" to "Instagram"),
        "tiktok" to ("com.zhiliaoapp.musically" to "TikTok"),
        "facebook lite" to ("com.facebook.lite" to "Facebook Lite"),
        "facebook" to ("com.facebook.katana" to "Facebook"),
        "messenger" to ("com.facebook.orca" to "Messenger"),
        "telegram" to ("org.telegram.messenger" to "Telegram"),
        "chrome" to ("com.android.chrome" to "Chrome"),
        "spotify" to ("com.spotify.music" to "Spotify"),
        "camera" to ("com.android.camera" to "Camera")
    )

    // Offline reference rates expressed as NPR per 1 unit of foreign currency.
    // INR / IC is pegged by Nepal Rastra Bank at exactly 1.60 NPR.
    private val NPR_PER_UNIT: Map<String, Double> = mapOf(
        "NPR" to 1.0,
        "INR" to 1.60,
        "USD" to 136.0,
        "EUR" to 147.0,
        "GBP" to 172.0,
        "AUD" to 88.0,
        "CAD" to 99.0,
        "AED" to 37.0,
        "QAR" to 37.3,
        "SAR" to 36.2,
        "MYR" to 30.8,
        "JPY" to 0.90,
        "KRW" to 0.098,
        "CNY" to 18.8
    )

    private val CURRENCY_ALIAS_MAP: List<Pair<Regex, String>> = listOf(
        Regex("\\b(npr|rs|rupee|rupees|rupaiya|rupiya|nepali rupaiya|nepali rupee|nepali rupees|nepal rs)\\b|रुपैयाँ|रुपैया|नेपाली रुपैयाँ|नेपाली") to "NPR",
        Regex("\\b(inr|ic|indian rupee|indian rupees|bharu)\\b|भारु|भारतीय रुपैयाँ") to "INR",
        Regex("\\b(usd|dollar|dollars|us dollar|us dollars)\\b|डलर|\\$") to "USD",
        Regex("\\b(eur|euro|euros)\\b|युरो|€") to "EUR",
        Regex("\\b(gbp|pound|pounds)\\b|पाउन्ड|£") to "GBP",
        Regex("\\b(aud|australian dollar)\\b") to "AUD",
        Regex("\\b(cad|canadian dollar)\\b") to "CAD",
        Regex("\\b(aed|dirham|dirhams)\\b") to "AED",
        Regex("\\b(qar|riyal|qatari riyal)\\b") to "QAR",
        Regex("\\b(sar|saudi riyal)\\b") to "SAR",
        Regex("\\b(myr|ringgit)\\b") to "MYR",
        Regex("\\b(jpy|yen)\\b") to "JPY",
        Regex("\\b(krw|won)\\b") to "KRW",
        Regex("\\b(cny|yuan|rmb)\\b") to "CNY"
    )

    private val NUM_FMT = DecimalFormat("#,##0.##")
    private val DEVANAGARI_DIGITS = mapOf(
        '०' to '0', '१' to '1', '२' to '2', '३' to '3', '४' to '4',
        '५' to '5', '६' to '6', '७' to '7', '८' to '8', '९' to '9'
    )

    private fun normalizeDigits(raw: String): String = buildString(raw.length) {
        for (ch in raw) append(DEVANAGARI_DIGITS[ch] ?: ch)
    }

    private fun cleanPhrase(raw: String): String =
        normalizeDigits(raw)
            .trim()
            .lowercase(Locale.US)
            .trimEnd('.', '?', '!', '।', ',')
            .replace(Regex("\\s+"), " ")

    fun tryNepaliSmallTalk(context: Context, raw: String): String? {
        val norm = cleanPhrase(raw)
        val userName = AgentPrefs.getUserName(context).trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        val devanagari = raw.any { it in '\u0900'..'\u097F' }
        val suffix = if (userName.isNotEmpty()) ", $userName" else ""
        return when {
            Regex("^(kasto (xau|chau|chha|xa|hunuhunchha)|sanchai (xau|chau|hunuhunchha)|कस्तो छौ|सञ्चै छौ|कस्तो हुनुहुन्छ)$").matches(norm) ->
                if (devanagari) "म एकदम ठीक छु$suffix! भन्नुस्, के सहयोग गरौं?" else "Ma ekdam thik xu$suffix! Bhannus, k sahayog garau?"
            Regex("^(k (xa|cha|chha)( khabar)?|ke (cha|xa|chha)( khabar)?|khabar k (xa|cha)|के छ( खबर)?|खबर के छ)$").matches(norm) ->
                if (devanagari) "सबै ठीक छ$suffix! आज के काम छ भन्नुस्।" else "Sabai thik xa$suffix! Aaja k kaam xa bhannus."
            Regex("^(timro naam (ke|k) ho|timi ko hau|तिम्रो नाम के हो|तिमी को हौ)$").matches(norm) ->
                if (devanagari) "मेरो नाम Tomodachi हो — तपाईंको फास्ट अन-डिभाइस साथी!" else "Mero naam Tomodachi ho — tapai ko fast on-device sathi!"
            Regex("^(dhanyabad|dhanyawad|dherai dhanyabad|धन्यवाद|धेरै धन्यवाद)$").matches(norm) ->
                if (devanagari) "स्वागत छ$suffix! अरू केही चाहियो भने भन्नुस्।" else "Swagat xa$suffix! Aru kehi chaiyo bhane bhannus."
            Regex("^(namaste|namaskar|hello|hey|hi)$").matches(norm) && raw.contains("नमस्ते") ->
                "नमस्ते$suffix! म तयार छु।"
            else -> null
        }
    }

    fun tryOfflineCurrency(raw: String): String? {
        val norm = cleanPhrase(raw)
        if (norm.isBlank()) return null
        val wantsConversion = Regex("\\b(to|in|into|kati|hunxa|huncha|hunchha|convert|barabar|कति|हुन्छ|बराबर)\\b").containsMatchIn(norm)
        if (!wantsConversion) return null

        val amountMatch = Regex("(\\d+(?:[.,]\\d+)?)").find(norm.replace(",", "")) ?: return null
        val amount = amountMatch.groupValues[1].toDoubleOrNull() ?: return null
        if (amount <= 0.0 || amount > 1_000_000_000.0) return null

        val hits = mutableListOf<Pair<Int, String>>()
        for ((rx, code) in CURRENCY_ALIAS_MAP) {
            rx.find(norm)?.let { m ->
                hits.add(m.range.first to code)
            }
        }
        val ordered = hits.sortedBy { it.first }.map { it.second }.distinct()
        if (ordered.isEmpty()) return null

        val from = ordered[0]
        val to = ordered.getOrNull(1) ?: if (from == "NPR") "USD" else "NPR"
        if (from == to) return null

        val fromRate = NPR_PER_UNIT[from] ?: return null
        val toRate = NPR_PER_UNIT[to] ?: return null
        val nprValue = amount * fromRate
        val converted = nprValue / toRate
        val exactPeg = setOf(from, to) == setOf("INR", "NPR")
        val note = if (exactPeg) "(exact 1.60 peg)" else "(offline approx rate)"
        return "${NUM_FMT.format(amount)} $from ≈ ${NUM_FMT.format(converted)} $to $note"
    }

    fun tryOfflineMath(raw: String): String? {
        var norm = cleanPhrase(raw)
        if (norm.isBlank()) return null

        // Avoid hijacking currency queries, phone numbers, times (6:30), or dates (2026-12-31)
        if (CURRENCY_ALIAS_MAP.any { it.first.containsMatchIn(norm) }) return null
        if (Regex("\\b\\d{1,2}:\\d{2}\\b").containsMatchIn(norm)) return null
        if (Regex("\\b\\d{4}-\\d{2}-\\d{2}\\b").containsMatchIn(norm)) return null
        if (Regex("^\\+?\\d{9,15}$").matches(norm)) return null

        norm = norm
            .replace(Regex("^(calculate|calc|what is|whats|what's|hisab gara|hisab|गणना गर|हिसाब गर)\\s+"), "")
            .replace(Regex("\\s*(kati hunxa|kati huncha|kati hunchha|kati ho|कति हुन्छ|equals|=)$"), "")
            .replace("vat", "")
            .replace("×", "*")
            .replace("÷", "/")
            .replace(Regex("(?<=\\d)\\s*x\\s*(?=\\d)"), "*")
            .replace(",", "")
            .trim()

        // Pattern A: "18% of 4500"
        Regex("^(\\d+(?:\\.\\d+)?)\\s*%\\s*(?:of|ko)\\s*(\\d+(?:\\.\\d+)?)$").matchEntire(norm)?.let { m ->
            val pct = m.groupValues[1].toDoubleOrNull() ?: return null
            val base = m.groupValues[2].toDoubleOrNull() ?: return null
            val res = base * pct / 100.0
            return "${NUM_FMT.format(pct)}% of ${NUM_FMT.format(base)} = ${NUM_FMT.format(res)}"
        }

        // Pattern B: "2500 + 13%" or "2500 - 10%"
        Regex("^(\\d+(?:\\.\\d+)?)\\s*([+-])\\s*(\\d+(?:\\.\\d+)?)\\s*%$").matchEntire(norm)?.let { m ->
            val base = m.groupValues[1].toDoubleOrNull() ?: return null
            val op = m.groupValues[2]
            val pct = m.groupValues[3].toDoubleOrNull() ?: return null
            val delta = base * pct / 100.0
            val res = if (op == "+") base + delta else base - delta
            return "${NUM_FMT.format(base)} $op ${NUM_FMT.format(pct)}% = ${NUM_FMT.format(res)}"
        }

        // Pattern C: safe arithmetic expression containing at least one operator
        if (!Regex("^[0-9+\\-*/().\\s%]+$").matches(norm)) return null
        if (!Regex("[+\\-*/%]").containsMatchIn(norm)) return null
        if (!Regex("\\d").containsMatchIn(norm)) return null

        val value = evalSafeArithmetic(norm) ?: return null
        if (!value.isFinite()) return null
        return "$norm = ${NUM_FMT.format(value)}"
    }

    private fun evalSafeArithmetic(expr: String): Double? {
        val clean = expr.replace(Regex("\\s+"), "")
        val parser = object {
            var pos = 0
            fun peek(): Char = if (pos < clean.length) clean[pos] else '\u0000'
            fun consume(): Char = clean[pos++]

            fun parseExpression(): Double {
                var x = parseTerm()
                while (pos < clean.length) {
                    x = when (peek()) {
                        '+' -> { consume(); x + parseTerm() }
                        '-' -> { consume(); x - parseTerm() }
                        else -> return x
                    }
                }
                return x
            }

            fun parseTerm(): Double {
                var x = parseFactor()
                while (pos < clean.length) {
                    x = when (peek()) {
                        '*' -> { consume(); x * parseFactor() }
                        '/' -> {
                            consume()
                            val d = parseFactor()
                            if (d == 0.0) throw ArithmeticException("div0")
                            x / d
                        }
                        else -> return x
                    }
                }
                return x
            }

            fun parseFactor(): Double {
                if (peek() == '+') { consume(); return parseFactor() }
                if (peek() == '-') { consume(); return -parseFactor() }
                var x: Double
                if (peek() == '(') {
                    consume()
                    x = parseExpression()
                    if (peek() != ')') throw IllegalArgumentException("unclosed")
                    consume()
                } else {
                    val start = pos
                    while (pos < clean.length && (clean[pos].isDigit() || clean[pos] == '.')) pos++
                    if (pos == start) throw IllegalArgumentException("num")
                    x = clean.substring(start, pos).toDouble()
                }
                while (peek() == '%') {
                    consume()
                    x /= 100.0
                }
                return x
            }
        }

        return runCatching {
            val out = parser.parseExpression()
            if (parser.pos == clean.length) out else null
        }.getOrNull()
    }

    fun buildMapsIntent(raw: String): Pair<Intent, String>? {
        val norm = cleanPhrase(raw)
        val navDestination = listOf(
            Regex("^(?:navigate to|directions to|route to)\\s+(.+)$"),
            Regex("^(.+?)\\s+(?:jane bato(?: dekhau)?|samma bato(?: dekhau)?|ko bato(?: dekhau)?|जाने बाटो(?: देखाऊ)?|सम्म बाटो)$")
        ).firstNotNullOfOrNull { it.matchEntire(norm)?.groupValues?.get(1)?.trim() }

        if (!navDestination.isNullOrBlank()) {
            val encoded = URLEncoder.encode(navDestination, StandardCharsets.UTF_8.name())
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$encoded"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return intent to navDestination
        }

        val searchQuery = listOf(
            Regex("^(.+?)\\s+(?:ko map khola|map khola|को म्याप खोल)$"),
            Regex("^(?:map ma|maps ma)\\s+(.+?)\\s+(?:khoja|dekhau|search gara|khola)$"),
            Regex("^(?:nearby|najik ko|najikko)\\s+(.+?)\\s*(?:khoja|dekhau|search gara|find)?$")
        ).firstNotNullOfOrNull { it.matchEntire(norm)?.groupValues?.get(1)?.trim() }

        if (!searchQuery.isNullOrBlank()) {
            val encoded = URLEncoder.encode(searchQuery, StandardCharsets.UTF_8.name())
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=$encoded"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            return intent to searchQuery
        }
        return null
    }

    fun buildCalendarInsertIntent(raw: String, nowMs: Long = System.currentTimeMillis()): Pair<Intent, String>? {
        val norm = cleanPhrase(raw)
        val rawBody = listOf(
            Regex("^(?:add calendar event|calendar event|create event)\\s+(.+)$"),
            Regex("^schedule\\s+(.+?)\\s+on calendar$"),
            Regex("^calendar ma\\s+(.+?)\\s+(?:rakha|add gara|thapa|set gara)$"),
            Regex("^क्यालेन्डरमा\\s+(.+?)\\s+(?:राख|थप)$")
        ).firstNotNullOfOrNull { it.matchEntire(norm)?.groupValues?.get(1)?.trim() }
            ?: return null

        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        var title = rawBody
        if (Regex("\\b(tomorrow|bholi|भोलि)\\b").containsMatchIn(title)) {
            cal.add(Calendar.DAY_OF_YEAR, 1)
            title = title.replace(Regex("\\b(tomorrow|bholi|भोलि)\\b"), "").trim()
        }

        val timeMatch = Regex("\\b(?:at\\s+)?(\\d{1,2})(?::(\\d{2}))?\\s*(am|pm|baje|बजे)\\b").find(title)
        if (timeMatch != null) {
            var hour = timeMatch.groupValues[1].toIntOrNull() ?: 9
            val minute = timeMatch.groupValues[2].toIntOrNull() ?: 0
            val suffix = timeMatch.groupValues[3]
            if (suffix == "pm" && hour in 1..11) hour += 12
            if (suffix == "am" && hour == 12) hour = 0
            cal.set(Calendar.HOUR_OF_DAY, hour.coerceIn(0, 23))
            cal.set(Calendar.MINUTE, minute.coerceIn(0, 59))
            cal.set(Calendar.SECOND, 0)
            cal.set(Calendar.MILLISECOND, 0)
            title = title.removeRange(timeMatch.range).trim()
        }

        val finalTitle = title.replace(Regex("\\s+"), " ").trim().ifBlank { "Tomodachi Event" }
        val startMs = cal.timeInMillis
        val endMs = startMs + 60L * 60L * 1000L
        val intent = Intent(Intent.ACTION_INSERT)
            .setData(CalendarContract.Events.CONTENT_URI)
            .putExtra(CalendarContract.Events.TITLE, finalTitle)
            .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMs)
            .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, endMs)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent to finalTitle
    }

    fun buildWhatsAppDirectIntent(raw: String): Pair<Intent, String>? {
        val norm = normalizeDigits(raw).trim()
        val match = Regex("(?i)^(?:whatsapp\\s+(?:to\\s+)?(\\+?\\d{10,13})(?:\\s+(.+))?|(\\+?\\d{10,13})\\s+ma\\s+whatsapp\\s+(?:gara|gar|pathau)(?:\\s+(.+))?)$")
            .matchEntire(norm) ?: return null
        val rawPhone = (match.groupValues[1].ifBlank { match.groupValues[3] }).replace(Regex("[^0-9]"), "")
        val message = (match.groupValues[2].ifBlank { match.groupValues[4] }).trim()
        val normalizedPhone = when {
            rawPhone.length == 10 && (rawPhone.startsWith("98") || rawPhone.startsWith("97")) -> "977$rawPhone"
            else -> rawPhone
        }
        val encodedText = if (message.isNotEmpty()) {
            "&text=" + URLEncoder.encode(message, StandardCharsets.UTF_8.name())
        } else ""
        val uri = Uri.parse("https://api.whatsapp.com/send?phone=$normalizedPhone$encodedText")
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent to normalizedPhone
    }

    fun buildDialerIntent(raw: String): Pair<Intent, String>? {
        val norm = cleanPhrase(raw)
        val phone = listOf(
            Regex("^dial\\s+(\\+?\\d[\\d\\s-]{6,15})$"),
            Regex("^(\\+?\\d[\\d\\s-]{6,15})\\s+dial\\s+(?:gara|gar)$")
        ).firstNotNullOfOrNull { it.matchEntire(norm)?.groupValues?.get(1)?.replace(Regex("[^+0-9]"), "") }
            ?: return null
        val intent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:$phone")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent to phone
    }

    fun buildSettingsPanelIntent(raw: String): Pair<Intent, String>? {
        val norm = cleanPhrase(raw)
        return when {
            Regex("^(wifi|wi-fi|वाइफाइ)(?: settings?)? (khola|open|setting|settings|खोल).*").matches(norm) ||
                norm in setOf("wifi settings", "open wifi settings") ->
                Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) to "Wi-Fi Settings"
            Regex("^(bluetooth|ब्लुटुथ)(?: settings?)? (khola|open|setting|settings|खोल).*").matches(norm) ||
                norm in setOf("bluetooth settings", "open bluetooth settings") ->
                Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) to "Bluetooth Settings"
            Regex("^(hotspot|हटस्पट)(?: settings?)? (khola|open|setting|settings|खोल).*").matches(norm) ||
                norm in setOf("hotspot settings", "open hotspot settings") ->
                Intent(Settings.ACTION_WIRELESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) to "Hotspot / Network Settings"
            Regex("^(display|screen|brightness|डिस्प्ले)(?: settings?)? (khola|open|setting|settings|खोल).*").matches(norm) ||
                norm in setOf("display settings", "open display settings") ->
                Intent(Settings.ACTION_DISPLAY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) to "Display Settings"
            Regex("^(sound|audio|volume|साउन्ड)(?: settings?)? (khola|open|setting|settings|खोल).*").matches(norm) ||
                norm in setOf("sound settings", "open sound settings") ->
                Intent(Settings.ACTION_SOUND_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) to "Sound Settings"
            Regex("^(battery|ब्याट्री)(?: settings?)? (khola|open|setting|settings|खोल).*").matches(norm) ||
                norm in setOf("battery settings", "open battery settings") ->
                Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) to "Battery Settings"
            Regex("^(storage|स्टोरेज)(?: settings?)? (khola|open|setting|settings|खोल).*").matches(norm) ||
                norm in setOf("storage settings", "open storage settings") ->
                Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) to "Storage Settings"
            else -> null
        }
    }

    fun tryExecuteFastAction(
        context: Context,
        backend: PhoneAgentBackend?,
        raw: String,
        onTogglePrivacyShield: ((Boolean) -> Unit)? = null
    ): ReflexResult? {
        val norm = cleanPhrase(raw)
        if (norm.isEmpty()) return null

        // 1. Privacy Shield voice toggle
        Regex("^(?:privacy shield|privacy mode|strict offline mode|on[- ]device only mode)\\s+(on|off)(?:\\s+(?:gara|gar|karo|rakh|rakha))?$")
            .matchEntire(norm)?.let { m ->
                val enable = m.groupValues[1] == "on"
                AgentPrefs.setStrictOnDevicePrivacyEnabled(context, enable)
                McpState.setPrivacyShieldEnabled(enable)
                onTogglePrivacyShield?.invoke(enable) ?: VoiceAssistantEngine.notifyPrivacyShieldIfInitialized(enable)
                val reply = if (enable) {
                    "Privacy Shield ON — aba sabai 100% On-Device chalxa, zero cloud!"
                } else {
                    "Privacy Shield OFF — normal auto mode active."
                }
                return ReflexResult(true, reply, "privacy_shield($enable)")
            }

        // 2. Nepali Flashlight / Torch
        when {
            Regex("^(?:batti|torch|flashlight)\\s+(?:bala|bal|khola|on gara|on gar|baldeu)$").matches(norm) ||
                norm in setOf("बत्ती बाल", "टर्च बाल") -> {
                val res = SystemSettingsHub.setFlashlight(context, true)
                return ReflexResult(true, if (res.ok) "Batti baldiye!" else res.detail, "nepali_torch_on")
            }
            Regex("^(?:batti|torch|flashlight)\\s+(?:nibhau|nibha|banda gara|banda gar|off gara|off gar)$").matches(norm) ||
                norm in setOf("बत्ती निभाऊ", "टर्च निभाऊ") -> {
                val res = SystemSettingsHub.setFlashlight(context, false)
                return ReflexResult(true, if (res.ok) "Batti nibhaye!" else res.detail, "nepali_torch_off")
            }
        }

        // 3. Nepali Volume Control
        when {
            Regex("^(?:aawaj|awaj|volume|sound)\\s+(?:badhau|badha|thulo gara|thulo gar|badhaideu)$").matches(norm) ||
                norm in setOf("आवाज बढाऊ", "भोल्युम बढाऊ") -> {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI)
                return ReflexResult(true, "Aawaj badhaye!", "nepali_vol_up")
            }
            Regex("^(?:aawaj|awaj|volume|sound)\\s+(?:ghatau|ghata|sano gara|sano gar|ghataideu)$").matches(norm) ||
                norm in setOf("आवाज घटाऊ", "भोल्युम घटाऊ") -> {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI)
                return ReflexResult(true, "Aawaj ghataye!", "nepali_vol_down")
            }
            Regex("^(?:mute|aawaj banda|awaj banda|sound off)(?:\\s+(?:gara|gar))?$").matches(norm) -> {
                val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                am?.setStreamVolume(AudioManager.STREAM_MUSIC, 0, AudioManager.FLAG_SHOW_UI)
                return ReflexResult(true, "Mute gardiye!", "nepali_mute")
            }
        }

        // 4. Nepali Battery & Time/Date
        if (Regex("^(?:battery|charge)\\s+(?:kati|kati xa|kati cha|kati chha|percentage)$").matches(norm) ||
            norm in setOf("ब्याट्री कति छ", "चार्ज कति छ")
        ) {
            val snap = SystemSettingsHub.getDeviceState(context)
            val charging = if (snap.isCharging) " (charging ma xa)" else ""
            return ReflexResult(true, "Battery ${snap.batteryPercent}% xa$charging.", "nepali_battery")
        }
        if (Regex("^(?:kati bajyo|time kati (?:bhayo|bayo|xa|cha)|samaya kati bhayo|कति बज्यो)$").matches(norm)) {
            val timeStr = SimpleDateFormat("h:mm a", Locale.US).format(Date())
            return ReflexResult(true, "Ahile $timeStr bajyo.", "nepali_time")
        }
        if (Regex("^(?:aaja kun bar ho|aaja ko date|aaja k tarikh ho|आज कुन बार हो)$").matches(norm)) {
            val dateStr = SimpleDateFormat("EEEE, MMMM d", Locale.US).format(Date())
            return ReflexResult(true, "Aaja $dateStr ho.", "nepali_date")
        }

        // 5. Nepali Timers & Alarms
        Regex("^(\\d{1,3})\\s*(minute|min|minutes|मिनेट|second|sec|seconds|सेकेन्ड|सेकेण्ड)(?:\\s*को|\\s+ko)?\\s+(?:timer|टाइमर)(?:\\s+(?:rakha|rakh|lagau|set gara|set|राख|लगाऊ))?$")
            .matchEntire(norm)?.let { m ->
                val qty = m.groupValues[1].toIntOrNull()?.coerceIn(1, 360) ?: return null
                val unit = m.groupValues[2]
                val isSec = unit.startsWith("sec") || unit.startsWith("सेक")
                val seconds = if (isSec) qty else qty * 60
                val label = "$qty ${if (isSec) "sec" else "min"} timer"
                if (backend != null) {
                    val res = backend.call("set_timer", buildJsonObject {
                        put("seconds", seconds)
                        put("label", label)
                        put("skip_ui", true)
                    })
                    if (!res.isError) return ReflexResult(true, "$label rakhdiye!", "nepali_timer($seconds)")
                }
                val intent = Intent(AlarmClock.ACTION_SET_TIMER)
                    .putExtra(AlarmClock.EXTRA_LENGTH, seconds)
                    .putExtra(AlarmClock.EXTRA_MESSAGE, label)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
                return ReflexResult(true, if (ok) "$label rakhdiye!" else "Timer set garna milena.", "nepali_timer($seconds)")
            }

        Regex("^(?:(bihan|bihana|beluka|bihani|बिहान|बेलुका)\\s+)?(\\d{1,2})(?::(\\d{2}))?\\s*(?:baje|बजे|am|pm)(?:\\s*को|\\s+ko)?\\s+(?:alarm|अलार्म)(?:\\s+(?:rakha|rakh|lagau|set gara|set|राख|लगाऊ))?$")
            .matchEntire(norm)?.let { m ->
                val period = m.groupValues[1]
                var hour = m.groupValues[2].toIntOrNull() ?: return null
                val minute = m.groupValues[3].toIntOrNull() ?: 0
                val isPm = period in setOf("beluka", "बेलुका") || norm.contains("pm")
                if (isPm && hour in 1..11) hour += 12
                if (!isPm && period in setOf("bihan", "bihana", "bihani", "बिहान") && hour == 12) hour = 0
                hour = hour.coerceIn(0, 23)
                val min = minute.coerceIn(0, 59)
                val timeFmt = "%d:%02d".format(Locale.US, hour, min)
                if (backend != null) {
                    val res = backend.call("set_alarm", buildJsonObject {
                        put("hour", hour)
                        put("minute", min)
                        put("skip_ui", true)
                    })
                    if (!res.isError) return ReflexResult(true, "$timeFmt ko alarm rakhdiye!", "nepali_alarm($timeFmt)")
                }
                val intent = Intent(AlarmClock.ACTION_SET_ALARM)
                    .putExtra(AlarmClock.EXTRA_HOUR, hour)
                    .putExtra(AlarmClock.EXTRA_MINUTES, min)
                    .putExtra(AlarmClock.EXTRA_SKIP_UI, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
                return ReflexResult(true, if (ok) "$timeFmt ko alarm rakhdiye!" else "Alarm set garna milena.", "nepali_alarm($timeFmt)")
            }

        // 6. Nepali Screen OCR Copy
        if (norm in setOf("screen ko text copy gara", "screen scan gara", "screen ma k xa padha", "screen ma ke cha padha", "स्क्रीनको टेक्स्ट कपी गर")) {
            if (ai.skydive.agent.accessibility.SkydiveAccessibilityService.instance == null && !ScreenShareSessionHub.isActive()) {
                return ReflexResult(
                    true,
                    "Direct Screen Share ON xaina — Permissions ma 'Enable Screen & Floating Mode (No Shizuku)' thichnu.",
                    "nepali_ocr_unavailable"
                )
            }
            val ocr = runCatching { ImageToolsHub.extractScreenText(context, "auto") }.getOrNull()
            return if (ocr != null && ocr.ok && ocr.text.isNotBlank()) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Tomodachi OCR", ocr.text))
                ReflexResult(true, "Screen ko ${ocr.text.length} chars copy gardiye!", "nepali_ocr_copy")
            } else {
                ReflexResult(true, "Screen ma padhne text bhetiyena.", "nepali_ocr_empty")
            }
        }

        // 7. Offline Currency Converter & Safe Calculator
        tryOfflineCurrency(raw)?.let { msg ->
            return ReflexResult(true, msg, "offline_currency")
        }
        tryOfflineMath(raw)?.let { msg ->
            return ReflexResult(true, msg, "offline_math")
        }

        // 8. Zero-Accessibility Instant Android Intents (Maps, Calendar, WhatsApp Number, Dialer, Settings)
        buildMapsIntent(raw)?.let { (intent, dest) ->
            val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
            return ReflexResult(true, if (ok) "Maps ma $dest kholiraxu!" else "Google Maps kholna milena.", "maps_intent")
        }
        buildCalendarInsertIntent(raw)?.let { (intent, title) ->
            val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
            return ReflexResult(true, if (ok) "Calendar ma '$title' ko draft khole!" else "Calendar kholna milena.", "calendar_intent")
        }
        buildWhatsAppDirectIntent(raw)?.let { (intent, phone) ->
            val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
            return ReflexResult(true, if (ok) "WhatsApp ma $phone ko chat draft khole!" else "WhatsApp kholna milena.", "whatsapp_direct")
        }
        buildDialerIntent(raw)?.let { (intent, phone) ->
            val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
            return ReflexResult(true, if (ok) "Dialer ma $phone rakhe!" else "Dialer kholna milena.", "dialer_prefill")
        }
        buildSettingsPanelIntent(raw)?.let { (intent, label) ->
            val ok = runCatching { context.startActivity(intent); true }.getOrDefault(false)
            return ReflexResult(true, if (ok) "$label khole!" else "$label kholna milena.", "settings_panel")
        }

        // 9. Nepali YouTube Play / Search
        Regex("^youtube\\s+(?:ma|मा)\\s+(.+?)\\s+(?:bajau|lagau|play gara|search gara|khola|खोल|बजाऊ)$")
            .matchEntire(norm)?.let { m ->
                val query = m.groupValues[1].trim()
                if (query.isNotEmpty()) {
                    val ok = InstantIntentRouter.openYouTubeSearch(context, query)
                    return ReflexResult(true, if (ok) "YouTube ma '$query' bajairaxu!" else "YouTube kholna milena.", "nepali_youtube")
                }
            }

        // 10. Nepali App Open ("eSewa khola", "WhatsApp khola", etc.)
        Regex("^(.+?)\\s+(?:khola|kholnu|chalaunu|खोल)$").matchEntire(norm)?.let { m ->
            val target = m.groupValues[1].trim()
            val mapped = NEPAL_APP_ALIASES[target]
            if (mapped != null) {
                val (pkg, label) = mapped
                val launch = context.packageManager.getLaunchIntentForPackage(pkg)?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                }
                if (launch != null) {
                    val ok = runCatching { context.startActivity(launch); true }.getOrDefault(false)
                    return ReflexResult(true, if (ok) "$label khole!" else "$label kholna milena.", "nepali_open($pkg)")
                }
                return ReflexResult(true, "$label phone ma install xaina jasto xa.", "nepali_open_missing($pkg)")
            }
            if (backend != null) {
                val res = backend.call("open_app", buildJsonObject { put("app", target) })
                if (!res.isError) {
                    val detail = res.payload["detail"]?.jsonPrimitive?.contentOrNull ?: "$target khole!"
                    return ReflexResult(true, detail, "nepali_open($target)")
                }
            }
        }

        return null
    }
}

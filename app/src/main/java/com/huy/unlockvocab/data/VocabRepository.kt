package com.huy.unlockvocab.data

import android.content.Context
import android.util.Log
import com.huy.unlockvocab.data.db.AppDatabase
import com.huy.unlockvocab.data.db.BulkWordInput
import com.huy.unlockvocab.data.db.CefrLevel
import com.huy.unlockvocab.data.db.DictionaryEntry
import com.huy.unlockvocab.data.db.KhktTestRecord
import com.huy.unlockvocab.data.db.QuickDeleteCounts
import com.huy.unlockvocab.data.db.QuizOption
import com.huy.unlockvocab.data.db.QuizQuestion
import com.huy.unlockvocab.data.db.QuizQuestionStyle
import com.huy.unlockvocab.data.db.ResolvedPromptType
import com.huy.unlockvocab.data.db.ReviewLogEntity
import com.huy.unlockvocab.data.db.ReviewOutcome
import com.huy.unlockvocab.data.db.StatsSummary
import com.huy.unlockvocab.data.db.WordEntity
import com.huy.unlockvocab.data.prefs.SettingsStore
import com.huy.unlockvocab.domain.Sm2Scheduler
import com.huy.unlockvocab.security.IntegrityStatus
import com.huy.unlockvocab.security.OwnershipGuard
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class VocabRepository private constructor(private val appContext: Context) {
    val db = AppDatabase(appContext)
    val settingsStore = SettingsStore(appContext)

    fun ensureSeeded() {
        synchronized(seedLock) {
            db.ensurePrebuiltDictReady()
            val seededVersion = settingsStore.getSeededVersion()
            if (seededVersion < 3) {
                val levelCounts = db.getCefrLevelCounts()
                val hasC1C2Seed = (levelCounts["C1"]?.first ?: 0) > 0 && (levelCounts["C2"]?.first ?: 0) > 0
                if (db.getStudyWordCount() == 0 || !hasC1C2Seed) {
                    val seedJson = appContext.assets.open("vocab_seed.json").bufferedReader().use { it.readText() }
                    db.insertSeedWords(seedJson)
                    Log.d(TAG, "Seeded study_words: ${db.getStudyWordCount()} | dict_entries: ${db.getDictEntryCount()}")
                }
                settingsStore.setSeededVersion(3)
            }
        }
    }

    fun buildNextQuizQuestion(allowAutoAudio: Boolean = true): QuizQuestion? {
        ensureSeeded()
        val s = settingsStore.load()
        val now = System.currentTimeMillis()
        val target = db.selectCandidateWord(
            policy = s.selectionPolicy,
            userLevel = s.userLevel,
            filterPos = s.filterPos,
            filterCefr = s.filterCefr,
            excludeWordId = settingsStore.getLastWordId(),
            nowMs = now
        ) ?: return null

        val extractedCloze = extractClozeFromExample(target)

        val promptType = when (s.questionStyle) {
            QuizQuestionStyle.EN_TO_VI -> ResolvedPromptType.EN_TO_VI
            QuizQuestionStyle.VI_TO_EN -> ResolvedPromptType.VI_TO_EN
            QuizQuestionStyle.LISTEN_TO_VI -> ResolvedPromptType.LISTEN_TO_VI
            QuizQuestionStyle.CLOZE_CONTEXT -> ResolvedPromptType.CLOZE_CONTEXT
            QuizQuestionStyle.AUTO_SM2 -> when {
                target.repetitions <= 1 -> ResolvedPromptType.EN_TO_VI
                target.repetitions >= 3 && extractedCloze != null -> ResolvedPromptType.CLOZE_CONTEXT
                allowAutoAudio && target.totalCorrect % 2 == 0 -> ResolvedPromptType.LISTEN_TO_VI
                else -> ResolvedPromptType.VI_TO_EN
            }
        }

        val clozeText = if (promptType == ResolvedPromptType.CLOZE_CONTEXT) {
            extractedCloze ?: buildFallbackCloze(target)
        } else {
            ""
        }

        val isEnglishAnswer = promptType == ResolvedPromptType.VI_TO_EN ||
            promptType == ResolvedPromptType.CLOZE_CONTEXT

        val options = if (isEnglishAnswer) {
            val distractors = db.getDistractorEnglishWords(target, 3)
            (listOf(QuizOption(target.word, isCorrect = true)) +
                distractors.map { QuizOption(it, isCorrect = false) }).shuffled()
        } else {
            val distractors = db.getDistractorMeanings(target, 3)
            (listOf(QuizOption(target.primaryMeaning, isCorrect = true)) +
                distractors.map { QuizOption(it, isCorrect = false) }).shuffled()
        }
        settingsStore.setLastWordId(target.id)
        return QuizQuestion(
            word = target,
            options = options,
            promptType = promptType,
            clozeSentence = clozeText
        )
    }

    private fun extractClozeFromExample(word: WordEntity): String? {
        val rawExample = word.example.trim()
        if (rawExample.isEmpty()) return null
        val enPart = rawExample.split(" — ", limit = 2).first().trim()
        val viPart = rawExample.split(" — ", limit = 2).getOrNull(1)?.trim().orEmpty()
        val escaped = Regex.escape(word.word.trim())
        val regex = if (" " in word.word) {
            Regex("(?i)\\b$escaped\\b")
        } else {
            Regex("(?i)\\b$escaped(?:s|es|ed|ing|d)?\\b")
        }
        if (!regex.containsMatchIn(enPart)) return null
        val maskedEn = regex.replaceFirst(enPart, "____")
        return if (viPart.isNotBlank()) "$maskedEn ($viPart)" else maskedEn
    }

    private fun buildFallbackCloze(word: WordEntity): String {
        val rawExample = word.example.trim()
        return if (rawExample.isNotEmpty()) {
            "$rawExample  [Điền: ____]"
        } else {
            "Điền từ (${word.pos}) có nghĩa \"${word.primaryMeaning}\": ____"
        }
    }

    fun recordOutcome(wordId: Long, outcome: ReviewOutcome, responseTimeMs: Long) {
        val current = db.getWordById(wordId) ?: return
        val now = System.currentTimeMillis()
        val updated = Sm2Scheduler.applyReview(current, outcome, responseTimeMs, now)
        if (outcome != ReviewOutcome.DISMISSED) {
            db.updateWordSm2(updated)
        }
        db.insertReviewLog(current, outcome, responseTimeMs, now)
        settingsStore.recordOutcomeForAdaptiveSnooze(outcome, now)
    }

    fun countMatchingFilter(filterPos: String, filterCefr: String): Int {
        ensureSeeded()
        return db.countMatchingFilter(filterPos, filterCefr)
    }

    fun getTodayAnsweredCount(): Int {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        return db.getTodayAnsweredCount(cal.timeInMillis)
    }

    fun searchDictionary(query: String): List<DictionaryEntry> {
        ensureSeeded()
        return db.searchDictionaryPrefix(query, limit = 15)
    }

    fun lookupDictionary(
        query: String,
        posFilter: String = "ALL",
        cefrFilter: String = "ALL",
        limit: Int = 80
    ): List<DictionaryEntry> {
        ensureSeeded()
        return db.lookupDictionary(query, posFilter, cefrFilter, limit)
    }

    fun getRelatedDictEntries(word: String, excludeId: Long, limit: Int = 8): List<DictionaryEntry> {
        ensureSeeded()
        return db.getRelatedDictEntries(word, excludeId, limit)
    }

    fun getStudyWordKeySet(): Set<String> {
        ensureSeeded()
        return db.getStudyWordKeySet()
    }

    fun addDictEntryToStudy(entry: DictionaryEntry): Long {
        ensureSeeded()
        val primary = entry.meanings.firstOrNull()?.trim().orEmpty()
        if (entry.word.isBlank() || primary.isEmpty()) return -1L
        return db.upsertStudyWord(
            word = entry.word,
            pos = entry.pos,
            ipa = entry.ipa,
            cefr = entry.cefr,
            topic = "Dict-${entry.cefr.ifBlank { "Lookup" }}",
            primaryMeaning = primary,
            extraMeanings = entry.meanings.drop(1),
            example = entry.example,
            isCustom = false
        )
    }

    fun addOrUpdateCustomWord(
        word: String,
        pos: String,
        ipa: String,
        cefr: String,
        topic: String,
        primaryMeaning: String,
        extraMeanings: List<String>,
        example: String,
        isCustom: Boolean,
        editingWordId: Long? = null
    ): Long {
        ensureSeeded()
        return db.upsertStudyWord(
            word = word,
            pos = pos,
            ipa = ipa,
            cefr = cefr,
            topic = topic,
            primaryMeaning = primaryMeaning,
            extraMeanings = extraMeanings,
            example = example,
            isCustom = isCustom,
            editingWordId = editingWordId
        )
    }

    fun importTopicPack(packCode: String): Int {
        ensureSeeded()
        return db.importTopicPackFromDict(packCode)
    }

    fun importWordsByLevels(
        levels: List<String>,
        posFilter: String = "ALL",
        limit: Int = 50
    ): Int {
        ensureSeeded()
        return db.importWordsByLevels(levels, posFilter, limit)
    }

    fun getCefrLevelCounts(): Map<String, Pair<Int, Int>> {
        ensureSeeded()
        return db.getCefrLevelCounts()
    }

    fun getRemovableCefrCounts(): Map<String, Int> {
        ensureSeeded()
        return db.getRemovableCefrCounts()
    }

    fun removeWordsByLevels(
        levels: List<String>,
        posFilter: String = "ALL",
        limit: Int = 50
    ): Int {
        ensureSeeded()
        return db.removeWordsByLevels(levels, posFilter, limit)
    }

    fun getQuickDeleteCounts(): QuickDeleteCounts {
        ensureSeeded()
        return db.getQuickDeleteCounts()
    }

    fun deleteAllExceptCustomAndCorrect(): Int {
        ensureSeeded()
        return db.deleteAllExceptCustomAndCorrect()
    }

    fun deleteCorrectDefaultWords(): Int {
        ensureSeeded()
        return db.deleteCorrectDefaultWords()
    }

    fun getTotalDictEntryCount(): Int {
        ensureSeeded()
        return db.getDictEntryCount()
    }

    /**
     * Parses lines in either:
     * - 6-column AI prompt format: `word | pos | primaryMeaning; extra | /ipa/ | CEFR | example`
     * - 3-column legacy format: `word, pos, primaryMeaning; extra` (supporting `,` or `|`).
     */
    fun importBulkCsvLines(rawText: String): Int {
        ensureSeeded()
        val parsed = mutableListOf<BulkWordInput>()
        val bulletPrefixRegex = Regex("""^(?:[-*•]\s+|\d+[.)]\s+)""")
        val headerWords = setOf("word", "từ", "tu", "từ_tiếng_anh", "vocabulary")

        for (rawLine in rawText.lines()) {
            var line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("```") || line.startsWith("---")) continue
            line = line.replace(bulletPrefixRegex, "").trim()
            if (line.isEmpty()) continue

            val parts = if ('|' in line) {
                line.split('|', limit = 6)
            } else {
                line.split(',', limit = 3)
            }
            if (parts.size < 3) continue
            val w = parts[0].trim()
            if (w.lowercase() in headerWords) continue
            val pos = parts[1].trim()
            val meanings = parts[2].split(';').map { it.trim() }.filter { it.isNotEmpty() }
            if (w.isEmpty() || meanings.isEmpty()) continue

            val ipa = parts.getOrNull(3)?.trim().orEmpty()
            val cefr = parts.getOrNull(4)?.trim()?.uppercase()?.takeIf { it in CefrLevel.codes }.orEmpty()
            val example = parts.getOrNull(5)?.trim().orEmpty()
            parsed.add(
                BulkWordInput(
                    word = w,
                    pos = pos,
                    meanings = meanings,
                    ipa = ipa,
                    cefr = cefr,
                    example = example
                )
            )
        }
        if (parsed.isEmpty()) return 0
        return db.importBulkCustomWords(parsed)
    }

    fun getStudyWords(
        query: String = "",
        posFilter: String = "ALL",
        cefrFilter: String = "ALL",
        customOnly: Boolean = false
    ): List<WordEntity> {
        ensureSeeded()
        return db.getStudyWords(query, posFilter, cefrFilter, customOnly)
    }

    fun getTotalStudyWordCount(): Int {
        ensureSeeded()
        return db.getStudyWordCount()
    }

    fun deleteWord(id: Long) = db.deleteStudyWord(id)

    fun buildKhktAssessmentQuiz(levelFilter: String = "ALL", count: Int = 15): List<QuizQuestion> {
        ensureSeeded()
        val candidates = db.getAssessmentCandidateWords(levelFilter, count)
        return candidates.map { target ->
            val distractors = db.getDistractorMeanings(target, 3)
            val options = (listOf(QuizOption(target.primaryMeaning, isCorrect = true)) +
                distractors.map { QuizOption(it, isCorrect = false) }).shuffled()
            QuizQuestion(
                word = target,
                options = options,
                promptType = ResolvedPromptType.EN_TO_VI
            )
        }
    }

    fun getKhktTestRecords(): List<KhktTestRecord> = settingsStore.getKhktTestRecords()

    fun saveKhktTestResult(
        testType: String,
        level: String,
        score: Int,
        totalQuestions: Int,
        avgResponseMs: Long
    ): KhktTestRecord {
        val now = System.currentTimeMillis()
        val record = KhktTestRecord(
            id = now,
            testType = testType,
            level = level,
            score = score,
            totalQuestions = totalQuestions,
            avgResponseMs = avgResponseMs,
            timestamp = now
        )
        settingsStore.addKhktTestRecord(record)
        return record
    }

    @Volatile
    private var cachedIntegrity: IntegrityStatus? = null

    private fun activeCsvWatermark(): String {
        val base = OwnershipGuard.csvWatermark()
        val status = verifyOwnershipIntegrity()
        return if (status.isAuthentic) base else "TAMPERED_UNAUTHORIZED_${status.reason}_$base"
    }

    fun exportKhktTestsToCsv(): File {
        val dir = appContext.getExternalFilesDir(null) ?: appContext.filesDir
        val outFile = File(dir, "unlockvocab_pre_post_tests.csv")
        val records = getKhktTestRecords().sortedBy { it.timestamp }
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val watermark = activeCsvWatermark()
        outFile.bufferedWriter(Charsets.UTF_8).use { w ->
            w.write("id,test_type,level,score,total_questions,accuracy_percent,avg_response_ms,timestamp_ms,datetime,origin_watermark\n")
            for (r in records) {
                val dt = sdf.format(Date(r.timestamp))
                w.write(
                    "${r.id},${r.testType},${r.level},${r.score},${r.totalQuestions}," +
                        "${r.accuracyPercent},${r.avgResponseMs},${r.timestamp},\"$dt\",\"$watermark\"\n"
                )
            }
        }
        return outFile
    }

    fun verifyOwnershipIntegrity(forceRefresh: Boolean = true): IntegrityStatus {
        if (!forceRefresh) {
            cachedIntegrity?.let { return it }
        }
        ensureSeeded()
        return OwnershipGuard.verifyIntegrity(appContext, db).also {
            cachedIntegrity = it
        }
    }

    fun getStatsSummary(): StatsSummary {
        ensureSeeded()
        return db.getStatsSummary()
    }

    fun getRecentLogs(): List<ReviewLogEntity> = db.getRecentLogs(limit = 50)

    fun exportLogsToCsv(): File {
        val dir = appContext.getExternalFilesDir(null) ?: appContext.filesDir
        val outFile = File(dir, "unlockvocab_review_logs.csv")
        val logs = db.getAllLogsChronological()
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val watermark = activeCsvWatermark()
        outFile.bufferedWriter(Charsets.UTF_8).use { w ->
            w.write("id,word_id,word,pos,outcome,response_time_ms,timestamp_ms,datetime,origin_watermark\n")
            for (log in logs) {
                val safeWord = log.word.replace("\"", "\"\"")
                val dt = sdf.format(Date(log.timestamp))
                w.write("${log.id},${log.wordId},\"$safeWord\",${log.pos},${log.outcome.name},${log.responseTimeMs},${log.timestamp},\"$dt\",\"$watermark\"\n")
            }
        }
        return outFile
    }

    fun exportWordsToCsv(): File {
        val dir = appContext.getExternalFilesDir(null) ?: appContext.filesDir
        val outFile = File(dir, "unlockvocab_study_words.csv")
        val words = db.getAllStudyWordsForExport()
        val watermark = activeCsvWatermark()
        outFile.bufferedWriter(Charsets.UTF_8).use { w ->
            w.write("id,word,pos,ipa,cefr,topic,primary_meaning,extra_meanings,repetitions,interval_days,ease_factor,total_correct,total_wrong,is_custom,origin_watermark\n")
            for (item in words) {
                fun esc(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
                w.write(
                    "${item.id},${esc(item.word)},${item.pos},${esc(item.ipa)},${esc(item.cefr)},${esc(item.topic)}," +
                        "${esc(item.primaryMeaning)},${esc(item.extraMeanings.joinToString("; "))}," +
                        "${item.repetitions},${item.intervalDays},${"%.2f".format(Locale.US, item.easeFactor)}," +
                        "${item.totalCorrect},${item.totalWrong},${if (item.isCustom) 1 else 0},\"$watermark\"\n"
                )
            }
        }
        return outFile
    }

    companion object {
        private const val TAG = "UnlockVocab"
        private val seedLock = Any()

        const val AI_BULK_IMPORT_PROMPT = """Hãy trích xuất từ vựng tiếng Anh từ dữ liệu tôi gửi kèm (có thể là 1 từ đơn, danh sách từ, ảnh chụp sách/vở/từ điển/đề thi, đoạn văn, tài liệu hoặc ghi chú) để tôi nhập vào ứng dụng UnlockVocab.

Ràng buộc NỘI DUNG (BẮT BUỘC TUYỆT ĐỐI):
- CHỈ trích xuất ĐÚNG các từ/cụm từ MỤC TIÊU (từ chính / tiêu đề mục từ / từ được liệt kê) có trong dữ liệu tôi cung cấp.
- TUYỆT ĐỐI KHÔNG trích xuất từ hoặc cụm từ nằm bên trong câu mẫu, câu ví dụ minh họa, câu giải thích, phần dịch nghĩa hay mục "từ liên quan / đồng nghĩa / cụm từ mở rộng" đi kèm (ví dụ: ảnh chụp mục từ "weight" có câu mẫu chứa "weight gain" hay "weight problem" thì CHỈ lấy đúng 1 từ "weight", KHÔNG lấy "weight gain" hay "weight problem").
- TUYỆT ĐỐI KHÔNG tự bịa, KHÔNG tự mở rộng, KHÔNG tự sinh thêm collocation, họ từ (word family) hay từ liên quan không phải mục từ chính.
- Nếu dữ liệu là 1 mục từ đơn → CHỈ xuất ĐÚNG 1 dòng duy nhất cho mục từ đó.
- Nếu dữ liệu là danh sách / bảng N mục từ → xuất ĐÚNG N dòng tương ứng với từng mục từ chính, KHÔNG thêm bớt.
- Chỉ khi dữ liệu là đoạn văn / bài đọc thuần túy (không có danh sách mục từ riêng) mới trích các từ vựng quan trọng xuất hiện trực tiếp trong đoạn văn đó, không tự thêm từ ngoài bài.
- Không lặp lại cùng một từ + từ loại.

Yêu cầu BẮT BUỘC về định dạng đầu ra:
- CHỈ xuất văn bản thuần (plain text), KHÔNG giải thích, KHÔNG tiêu đề, KHÔNG đánh số thứ tự, KHÔNG dùng Markdown (không ``` / ** / -).
- Mỗi dòng đúng 1 từ theo mẫu 6 cột ngăn cách bằng dấu gạch đứng "|":
từ_tiếng_anh | từ_loại | nghĩa_chính; nghĩa_phụ | /phiên_âm_IPA/ | cấp_độ_CEFR | câu_ví_dụ_tiếng_Anh — dịch_tiếng_Việt

Quy tắc từng cột:
1. từ_tiếng_anh: dạng nguyên mẫu chữ thường, đúng mục từ chính có trong dữ liệu.
2. từ_loại: CHỈ dùng 1 trong 7 mã: noun, verb, adj, adv, prep, phrase, other.
3. nghĩa_chính; nghĩa_phụ: tiếng Việt ngắn gọn, nghĩa chính trước, các nghĩa phụ ngăn bởi "; " (không dùng "|").
4. /phiên_âm_IPA/: phiên âm Mỹ chuẩn trong dấu /.../.
5. cấp_độ_CEFR: chọn 1 mã A1, A2, B1, B2, C1 hoặc C2.
6. câu_ví_dụ: 1 câu tiếng Anh ngắn chứa đúng từ đó, theo sau là " — " và bản dịch tiếng Việt.

Ví dụ (khi dữ liệu chỉ có 1 từ "algorithm"):
algorithm | noun | thuật toán; giải thuật | /ˈælɡərɪðəm/ | B2 | This algorithm solves the problem fast — Thuật toán này giải quyết vấn đề rất nhanh

Dữ liệu của tôi ở bên dưới / đính kèm:"""

        @Volatile
        private var instance: VocabRepository? = null

        fun getInstance(context: Context): VocabRepository =
            instance ?: synchronized(this) {
                instance ?: VocabRepository(context.applicationContext).also { instance = it }
            }
    }
}

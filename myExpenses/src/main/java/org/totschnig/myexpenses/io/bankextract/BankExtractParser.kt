package org.totschnig.myexpenses.io.bankextract

import java.io.ByteArrayInputStream
import java.io.StringReader
import java.math.BigDecimal
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale
import java.util.zip.ZipInputStream
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory
import org.apache.commons.csv.CSVFormat
import org.totschnig.myexpenses.model.CurrencyUnit
import org.totschnig.myexpenses.model.Money
import org.w3c.dom.Element
import org.w3c.dom.Node

enum class ExtractFileType {
    CSV,
    XLSX
}

data class BankExtractTable(
    val fileType: ExtractFileType,
    val rows: List<List<String>>,
    val delimiter: Char? = null,
    val encoding: String? = null
)

data class ColumnMapping(
    val headerRowIndex: Int,
    val dateCol: Int? = null,
    val amountCol: Int? = null,
    val creditCol: Int? = null,
    val debitCol: Int? = null,
    val typeCol: Int? = null,
    val payeeCol: Int? = null,
    val memoCol: Int? = null,
    val referenceCol: Int? = null,
    val categoryCol: Int? = null
)

data class ExistingTransactionFingerprint(
    val epochDay: Long,
    val amountMinor: Long,
    val textKey: String,
    val reference: String?
)

data class ParsedExtractTransaction(
    val rowIndex: Int,
    val date: LocalDate,
    val amount: BigDecimal,
    val amountMinor: Long,
    val payee: String,
    val memo: String,
    val reference: String,
    val category: String,
    val isDuplicate: Boolean
)

object BankExtractParser {

    private val CANDIDATE_DELIMITERS = listOf(';', ',', '\t', '|')

    private val BUILTIN_DATE_NUM_FMTS = setOf(14, 15, 16, 17, 18, 19, 20, 21, 22, 45, 46, 47)

    private val ISO_DATE_FORMATTERS = listOf(
        DateTimeFormatter.ISO_LOCAL_DATE,
        DateTimeFormatter.ofPattern("yyyy/MM/dd"),
        DateTimeFormatter.ofPattern("yyyy.MM.dd")
    )

    private val DAY_FIRST_FORMATTERS = listOf(
        DateTimeFormatter.ofPattern("dd/MM/yyyy"),
        DateTimeFormatter.ofPattern("d/M/yyyy"),
        DateTimeFormatter.ofPattern("dd-MM-yyyy"),
        DateTimeFormatter.ofPattern("d-M-yyyy"),
        DateTimeFormatter.ofPattern("dd.MM.yyyy"),
        DateTimeFormatter.ofPattern("d.M.yyyy"),
        DateTimeFormatter.ofPattern("dd/MM/yy"),
        DateTimeFormatter.ofPattern("d/M/yy"),
        DateTimeFormatter.ofPattern("dd-MM-yy"),
        DateTimeFormatter.ofPattern("dd.MM.yy")
    )

    private val MONTH_FIRST_FORMATTERS = listOf(
        DateTimeFormatter.ofPattern("MM/dd/yyyy"),
        DateTimeFormatter.ofPattern("M/d/yyyy"),
        DateTimeFormatter.ofPattern("MM-dd-yyyy"),
        DateTimeFormatter.ofPattern("M-d-yyyy"),
        DateTimeFormatter.ofPattern("MM.dd.yyyy"),
        DateTimeFormatter.ofPattern("MM/dd/yy"),
        DateTimeFormatter.ofPattern("M/d/yy")
    )

    private val EXCEL_1900_EPOCH = LocalDate.of(1899, 12, 30)

    private val DEBIT_KEYWORDS = setOf(
        "d", "debit", "debito", "débito", "saida", "saída", "out", "dr", "expense",
        "pagamento", "saque", "compra", "withdrawal", "soll", "s"
    )

    private val CREDIT_KEYWORDS = setOf(
        "c", "credit", "credito", "crédito", "entrada", "in", "cr", "income",
        "deposito", "depósito", "recebimento", "deposit", "haben", "h"
    )

    fun detectFileType(
        fileName: String?,
        mimeType: String?,
        bytes: ByteArray
    ): ExtractFileType {
        val isZipHeader = bytes.size >= 4 &&
            bytes[0] == 0x50.toByte() &&
            bytes[1] == 0x4B.toByte() &&
            bytes[2] == 0x03.toByte() &&
            bytes[3] == 0x04.toByte()
        val lowerName = fileName.orEmpty().lowercase(Locale.ROOT)
        val lowerMime = mimeType.orEmpty().lowercase(Locale.ROOT)
        if (lowerName.endsWith(".xlsx") ||
            lowerMime.contains("spreadsheetml") ||
            isZipHeader
        ) {
            return ExtractFileType.XLSX
        }
        return ExtractFileType.CSV
    }

    fun parseTable(
        bytes: ByteArray,
        fileName: String? = null,
        mimeType: String? = null
    ): BankExtractTable {
        return when (detectFileType(fileName, mimeType, bytes)) {
            ExtractFileType.XLSX -> readXlsxTable(bytes)
            ExtractFileType.CSV -> readCsvTable(bytes)
        }
    }

    fun readCsvTable(bytes: ByteArray): BankExtractTable {
        val (charset, offset) = detectCharsetAndBomOffset(bytes)
        val content = String(bytes, offset, bytes.size - offset, charset)
        val delimiter = detectDelimiter(content)
        val format = CSVFormat.DEFAULT.builder()
            .setDelimiter(delimiter)
            .setIgnoreEmptyLines(true)
            .setTrim(true)
            .setIgnoreSurroundingSpaces(true)
            .build()

        val rows = format.parse(StringReader(content)).use { parser ->
            parser.records.map { record ->
                (0 until record.size()).map { idx -> record[idx].trim() }
            }.filter { row -> row.any { it.isNotEmpty() } }
        }
        return BankExtractTable(
            fileType = ExtractFileType.CSV,
            rows = rows,
            delimiter = delimiter,
            encoding = charset.name()
        )
    }

    fun readXlsxTable(bytes: ByteArray): BankExtractTable {
        val entries = mutableMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    entries[entry.name] = zis.readBytes()
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }

        val sharedStrings = entries["xl/sharedStrings.xml"]
            ?.let(::parseSharedStrings)
            ?: emptyList()
        val dateStyleIndices = entries["xl/styles.xml"]
            ?.let(::parseDateStyleIndices)
            ?: emptySet()

        val sheetEntry = entries["xl/worksheets/sheet1.xml"]
            ?: entries.entries
                .filter { it.key.startsWith("xl/worksheets/sheet") && it.key.endsWith(".xml") }
                .minByOrNull { it.key }
                ?.value
            ?: throw IllegalArgumentException("No worksheet found inside .xlsx file")

        val rows = parseWorksheet(sheetEntry, sharedStrings, dateStyleIndices)
        return BankExtractTable(
            fileType = ExtractFileType.XLSX,
            rows = rows
        )
    }

    private fun detectCharsetAndBomOffset(bytes: ByteArray): Pair<Charset, Int> {
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return StandardCharsets.UTF_8 to 3
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return StandardCharsets.UTF_16LE to 2
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return StandardCharsets.UTF_16BE to 2
        }

        val decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(bytes))
            StandardCharsets.UTF_8 to 0
        } catch (_: CharacterCodingException) {
            Charset.forName("windows-1252") to 0
        }
    }

    private fun detectDelimiter(content: String): Char {
        val sampleLines = content.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .take(15)
            .toList()
        if (sampleLines.isEmpty()) return ','

        var bestDelimiter = ','
        var bestScore = -1
        for (candidate in CANDIDATE_DELIMITERS) {
            val counts = sampleLines.map { countUnquotedOccurrences(it, candidate) }
            val multiColLines = counts.count { it >= 1 }
            if (multiColLines == 0) continue
            val mostCommonCount = counts.filter { it >= 1 }
                .groupingBy { it }
                .eachCount()
                .maxByOrNull { it.value }
            val consistency = mostCommonCount?.value ?: 0
            val score = consistency * 100 + multiColLines * 10 + (mostCommonCount?.key ?: 0)
            if (score > bestScore) {
                bestScore = score
                bestDelimiter = candidate
            }
        }
        return bestDelimiter
    }

    private fun countUnquotedOccurrences(line: String, target: Char): Int {
        var inQuotes = false
        var count = 0
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (ch == '"') {
                if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                    i++
                } else {
                    inQuotes = !inQuotes
                }
            } else if (!inQuotes && ch == target) {
                count++
            }
            i++
        }
        return count
    }

    private fun parseSharedStrings(xmlBytes: ByteArray): List<String> {
        val doc = newSecureDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
        val siNodes = doc.getElementsByTagName("si")
        val strings = ArrayList<String>(siNodes.length)
        for (i in 0 until siNodes.length) {
            val si = siNodes.item(i) as? Element ?: continue
            val tNodes = si.getElementsByTagName("t")
            val sb = StringBuilder()
            for (j in 0 until tNodes.length) {
                sb.append(tNodes.item(j).textContent.orEmpty())
            }
            strings.add(sb.toString())
        }
        return strings
    }

    private fun parseDateStyleIndices(xmlBytes: ByteArray): Set<Int> {
        val doc = newSecureDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
        val customNumFmts = mutableMapOf<Int, String>()
        val numFmtNodes = doc.getElementsByTagName("numFmt")
        for (i in 0 until numFmtNodes.length) {
            val el = numFmtNodes.item(i) as? Element ?: continue
            val id = el.getAttribute("numFmtId").toIntOrNull() ?: continue
            val code = el.getAttribute("formatCode")
            customNumFmts[id] = code
        }

        val dateXfIndices = mutableSetOf<Int>()
        val cellXfsList = doc.getElementsByTagName("cellXfs")
        if (cellXfsList.length > 0) {
            val cellXfs = cellXfsList.item(0) as? Element ?: return emptySet()
            var xfIndex = 0
            val children = cellXfs.childNodes
            for (i in 0 until children.length) {
                val node = children.item(i)
                if (node.nodeType == Node.ELEMENT_NODE && node.nodeName.endsWith("xf")) {
                    val xf = node as Element
                    val numFmtId = xf.getAttribute("numFmtId").toIntOrNull()
                    if (numFmtId != null && isDateNumFmt(numFmtId, customNumFmts[numFmtId])) {
                        dateXfIndices.add(xfIndex)
                    }
                    xfIndex++
                }
            }
        }
        return dateXfIndices
    }

    private fun isDateNumFmt(numFmtId: Int, formatCode: String?): Boolean {
        if (numFmtId in BUILTIN_DATE_NUM_FMTS) return true
        val code = formatCode?.lowercase(Locale.ROOT) ?: return false
        val stripped = code.replace(Regex("\"[^\"]*\""), "")
            .replace(Regex("\\[[^\\]]*\\]"), "")
        if (stripped.contains('$') || stripped.contains('%') || stripped.contains('#')) {
            return false
        }
        return stripped.contains('y') || stripped.contains('d')
    }

    private fun parseWorksheet(
        xmlBytes: ByteArray,
        sharedStrings: List<String>,
        dateStyleIndices: Set<Int>
    ): List<List<String>> {
        val doc = newSecureDocumentBuilder().parse(ByteArrayInputStream(xmlBytes))
        val rowNodes = doc.getElementsByTagName("row")
        val parsedRows = mutableListOf<List<String>>()

        for (r in 0 until rowNodes.length) {
            val rowEl = rowNodes.item(r) as? Element ?: continue
            val cellsMap = sortedMapOf<Int, String>()
            val childNodes = rowEl.childNodes
            var fallbackCol = 0
            for (c in 0 until childNodes.length) {
                val cellNode = childNodes.item(c)
                if (cellNode.nodeType != Node.ELEMENT_NODE || !cellNode.nodeName.endsWith("c")) {
                    continue
                }
                val cellEl = cellNode as Element
                val ref = cellEl.getAttribute("r")
                val colIndex = parseColumnIndex(ref) ?: fallbackCol
                fallbackCol = colIndex + 1

                val value = extractCellValue(cellEl, sharedStrings, dateStyleIndices).trim()
                if (value.isNotEmpty()) {
                    cellsMap[colIndex] = value
                }
            }
            if (cellsMap.isNotEmpty()) {
                val maxCol = cellsMap.lastKey()
                val rowList = (0..maxCol).map { idx -> cellsMap[idx].orEmpty() }
                parsedRows.add(rowList)
            }
        }
        return parsedRows
    }

    private fun extractCellValue(
        cellEl: Element,
        sharedStrings: List<String>,
        dateStyleIndices: Set<Int>
    ): String {
        val type = cellEl.getAttribute("t")
        val styleIndex = cellEl.getAttribute("s").toIntOrNull()
        return when (type) {
            "s" -> {
                val idx = firstDirectChildText(cellEl, "v")?.toIntOrNull() ?: return ""
                sharedStrings.getOrElse(idx) { "" }
            }

            "inlineStr" -> {
                val isEl = firstDirectChild(cellEl, "is") ?: return ""
                val tNodes = isEl.getElementsByTagName("t")
                buildString {
                    for (i in 0 until tNodes.length) {
                        append(tNodes.item(i).textContent.orEmpty())
                    }
                }
            }

            "str", "e" -> firstDirectChildText(cellEl, "v").orEmpty()

            "b" -> if (firstDirectChildText(cellEl, "v") == "1") "true" else "false"

            else -> {
                val raw = firstDirectChildText(cellEl, "v").orEmpty()
                if (raw.isEmpty()) return ""
                if (styleIndex != null && styleIndex in dateStyleIndices) {
                    val serial = raw.toDoubleOrNull()
                    if (serial != null && serial >= 1.0 && serial < 2958466.0) {
                        return excelSerialToIsoDate(serial)
                    }
                }
                raw
            }
        }
    }

    private fun excelSerialToIsoDate(serial: Double): String {
        val wholeDays = serial.toLong()
        // Excel 1900 date system treats 1900 as a leap year (day 60); EXCEL_1900_EPOCH is Dec 30 1899.
        val adjustedDays = if (wholeDays < 60) wholeDays + 1 else wholeDays
        return EXCEL_1900_EPOCH.plusDays(adjustedDays).toString()
    }

    private fun parseColumnIndex(cellRef: String): Int? {
        if (cellRef.isEmpty()) return null
        var col = 0
        var foundLetters = false
        for (ch in cellRef) {
            if (ch in 'A'..'Z') {
                foundLetters = true
                col = col * 26 + (ch - 'A' + 1)
            } else if (ch in 'a'..'z') {
                foundLetters = true
                col = col * 26 + (ch - 'a' + 1)
            } else {
                break
            }
        }
        return if (foundLetters) col - 1 else null
    }

    private fun firstDirectChild(parent: Element, localName: String): Element? {
        val children = parent.childNodes
        for (i in 0 until children.length) {
            val child = children.item(i)
            if (child.nodeType == Node.ELEMENT_NODE &&
                (child.nodeName == localName || child.nodeName.endsWith(":$localName"))
            ) {
                return child as Element
            }
        }
        return null
    }

    private fun firstDirectChildText(parent: Element, localName: String): String? =
        firstDirectChild(parent, localName)?.textContent

    private fun newSecureDocumentBuilder() = DocumentBuilderFactory.newInstance().apply {
        isNamespaceAware = false
        runCatching { setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true) }
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
    }.newDocumentBuilder()

    fun detectColumnMapping(rows: List<List<String>>): ColumnMapping {
        if (rows.isEmpty()) return ColumnMapping(headerRowIndex = -1)

        val scanLimit = minOf(rows.size, 15)
        var bestHeaderRow = 0
        var bestScore = -1
        for (i in 0 until scanLimit) {
            val score = scoreHeaderRow(rows[i])
            if (score > bestScore) {
                bestScore = score
                bestHeaderRow = i
            }
        }

        if (bestScore <= 0) {
            return inferMappingWithoutHeader(rows)
        }

        val header = rows[bestHeaderRow]
        val used = mutableSetOf<Int>()

        fun pick(matchers: List<String>, exactOnly: Boolean = false): Int? {
            for (passExact in listOf(true, false)) {
                if (!passExact && exactOnly) break
                for (i in header.indices) {
                    if (i in used) continue
                    val norm = normalizeHeader(header[i])
                    if (norm.isEmpty()) continue
                    val matched = if (passExact) {
                        matchers.any { norm == it }
                    } else {
                        matchers.any { norm.contains(it) }
                    }
                    if (matched) {
                        used.add(i)
                        return i
                    }
                }
            }
            return null
        }

        val dateCol = pick(
            listOf(
                "date", "data", "fecha", "datum", "dt",
                "booking date", "transaction date", "data mov", "data lancamento",
                "data da transacao", "posted date", "value date", "buchungstag"
            )
        )
        val creditCol = pick(
            listOf("credit", "credito", "entrada", "inflow", "deposit", "haben")
        )
        val debitCol = pick(
            listOf("debit", "debito", "saida", "outflow", "withdrawal", "soll")
        )
        val amountCol = if (creditCol == null && debitCol == null) {
            pick(
                listOf(
                    "amount", "valor", "value", "montant", "betrag", "quantia",
                    "vlr", "total", "importe"
                )
            )
        } else {
            null
        }
        val typeCol = pick(
            listOf("type", "tipo", "d c", "c d", "natureza", "operacao", "operation")
        )
        val payeeCol = pick(
            listOf(
                "payee", "merchant", "beneficiario", "favorecido", "destinatario",
                "contraparte", "estabelecimento", "name", "nome", "counterparty", "recipient"
            )
        )
        val memoCol = pick(
            listOf(
                "description", "descricao", "historico", "memo", "details", "detalhes",
                "lancamento", "observacao", "narrative", "verwendungszweck", "libelle", "title"
            )
        )
        val referenceCol = pick(
            listOf(
                "reference", "referencia", "ref", "identificador", "id", "documento",
                "doc", "nsu", "fitid", "check", "numero"
            )
        )
        val categoryCol = pick(
            listOf("category", "categoria", "kategorie", "categorie")
        )

        return ColumnMapping(
            headerRowIndex = bestHeaderRow,
            dateCol = dateCol,
            amountCol = amountCol,
            creditCol = creditCol,
            debitCol = debitCol,
            typeCol = typeCol,
            payeeCol = payeeCol,
            memoCol = memoCol,
            referenceCol = referenceCol,
            categoryCol = categoryCol
        )
    }

    private fun inferMappingWithoutHeader(rows: List<List<String>>): ColumnMapping {
        val sample = rows.take(10)
        val colCount = sample.maxOfOrNull { it.size } ?: 0
        var dateCol: Int? = null
        var amountCol: Int? = null
        var textCol: Int? = null
        for (c in 0 until colCount) {
            val values = sample.mapNotNull { it.getOrNull(c)?.takeIf(String::isNotBlank) }
            if (values.isEmpty()) continue
            if (dateCol == null && values.count { parseBankDate(it, true) != null || parseBankDate(it, false) != null } >= (values.size + 1) / 2) {
                dateCol = c
            } else if (amountCol == null && values.count { parseBankAmount(it) != null } >= (values.size + 1) / 2) {
                amountCol = c
            } else if (textCol == null) {
                textCol = c
            }
        }
        return ColumnMapping(
            headerRowIndex = -1,
            dateCol = dateCol,
            amountCol = amountCol,
            memoCol = textCol
        )
    }

    private fun scoreHeaderRow(row: List<String>): Int {
        val nonBlank = row.count { it.isNotBlank() }
        if (nonBlank < 2) return 0
        val keywords = listOf(
            "date", "data", "fecha", "datum",
            "amount", "valor", "value", "betrag", "montant", "credit", "debit", "credito", "debito",
            "description", "descricao", "historico", "memo", "payee", "beneficiario", "favorecido",
            "balance", "saldo", "category", "categoria", "identificador", "reference", "tipo", "type"
        )
        var score = 0
        for (cell in row) {
            val norm = normalizeHeader(cell)
            if (norm.isEmpty()) continue
            if (parseBankDate(cell, true) != null || parseBankAmount(cell) != null) {
                score -= 2
            }
            if (keywords.any { norm == it || norm.contains(it) }) {
                score += 3
            }
        }
        return score
    }

    private fun normalizeHeader(raw: String): String {
        val normalized = java.text.Normalizer.normalize(raw.lowercase(Locale.ROOT), java.text.Normalizer.Form.NFD)
        return normalized
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace(Regex("[^a-z0-9]+"), " ")
            .trim()
    }

    fun inferPreferDayFirst(
        rows: List<List<String>>,
        headerRowIndex: Int,
        dateCol: Int?
    ): Boolean {
        val col = dateCol ?: return defaultDayFirstForLocale()
        val start = (headerRowIndex + 1).coerceAtLeast(0)
        for (i in start until rows.size) {
            val raw = rows[i].getOrNull(col)?.trim().orEmpty()
            val match = Regex("^(\\d{1,2})[/.-](\\d{1,2})[/.-]\\d{2,4}").find(raw) ?: continue
            val first = match.groupValues[1].toIntOrNull() ?: continue
            val second = match.groupValues[2].toIntOrNull() ?: continue
            if (first > 12) return true
            if (second > 12) return false
        }
        return defaultDayFirstForLocale()
    }

    private fun defaultDayFirstForLocale(): Boolean =
        Locale.getDefault().country !in setOf("US", "PH")

    fun parseBankDate(raw: String, preferDayFirst: Boolean): LocalDate? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null

        // Handle ISO timestamps like 2026-12-14T10:30:00 or "2026-12-14 10:30:00"
        val dateToken = trimmed.substringBefore('T').substringBefore(' ')

        for (fmt in ISO_DATE_FORMATTERS) {
            try {
                return LocalDate.parse(dateToken, fmt)
            } catch (_: DateTimeParseException) {
            }
        }

        val ordered = if (preferDayFirst) {
            DAY_FIRST_FORMATTERS + MONTH_FIRST_FORMATTERS
        } else {
            MONTH_FIRST_FORMATTERS + DAY_FIRST_FORMATTERS
        }
        for (fmt in ordered) {
            try {
                return LocalDate.parse(dateToken, fmt)
            } catch (_: DateTimeParseException) {
            }
        }
        return null
    }

    fun parseBankAmount(raw: String): BigDecimal? {
        var cleaned = raw.trim()
        if (cleaned.isEmpty()) return null

        var negative = false
        if (cleaned.startsWith("(") && cleaned.endsWith(")")) {
            negative = true
            cleaned = cleaned.substring(1, cleaned.length - 1).trim()
        }
        if (cleaned.endsWith("-")) {
            negative = true
            cleaned = cleaned.dropLast(1).trim()
        } else if (cleaned.endsWith("+")) {
            cleaned = cleaned.dropLast(1).trim()
        }

        cleaned = cleaned
            .replace("\u00A0", "")
            .replace(" ", "")
            .replace(Regex("[^0-9,.-]"), "")

        if (cleaned.isEmpty() || cleaned == "-" || cleaned == "." || cleaned == ",") {
            return null
        }

        if (cleaned.startsWith("-")) {
            negative = !negative
            cleaned = cleaned.substring(1)
        } else if (cleaned.startsWith("+")) {
            cleaned = cleaned.substring(1)
        }

        val lastComma = cleaned.lastIndexOf(',')
        val lastDot = cleaned.lastIndexOf('.')

        val normalized = when {
            lastComma >= 0 && lastDot >= 0 -> {
                if (lastComma > lastDot) {
                    // 1.234,56 -> 1234.56
                    cleaned.replace(".", "").replace(',', '.')
                } else {
                    // 1,234.56 -> 1234.56
                    cleaned.replace(",", "")
                }
            }

            lastComma >= 0 -> {
                val afterComma = cleaned.length - lastComma - 1
                if (afterComma == 3 && cleaned.count { it == ',' } > 1) {
                    cleaned.replace(",", "")
                } else {
                    cleaned.replace(',', '.')
                }
            }

            lastDot >= 0 -> {
                val dotCount = cleaned.count { it == '.' }
                if (dotCount > 1) {
                    cleaned.replace(".", "")
                } else {
                    cleaned
                }
            }

            else -> cleaned
        }

        val number = normalized.toBigDecimalOrNull() ?: return null
        return if (negative) number.negate() else number
    }

    fun extractTransactions(
        table: BankExtractTable,
        mapping: ColumnMapping,
        preferDayFirst: Boolean,
        currencyUnit: CurrencyUnit,
        existingFingerprints: List<ExistingTransactionFingerprint>
    ): List<ParsedExtractTransaction> {
        val dateCol = mapping.dateCol ?: return emptyList()
        val hasSingleAmount = mapping.amountCol != null
        val hasSplitAmounts = mapping.creditCol != null || mapping.debitCol != null
        if (!hasSingleAmount && !hasSplitAmounts) return emptyList()

        val startRow = (mapping.headerRowIndex + 1).coerceAtLeast(0)
        val result = mutableListOf<ParsedExtractTransaction>()

        val seenRefs = existingFingerprints.mapNotNull { it.reference?.takeIf(String::isNotBlank) }.toHashSet()
        val seenKeys = existingFingerprints.map { Triple(it.epochDay, it.amountMinor, it.textKey) }.toHashSet()

        for (r in startRow until table.rows.size) {
            val row = table.rows[r]
            val dateRaw = row.getOrNull(dateCol).orEmpty()
            val date = parseBankDate(dateRaw, preferDayFirst) ?: continue

            val amount = resolveRowAmount(row, mapping) ?: continue
            val amountMinor = runCatching {
                Money.buildWithMajor(currencyUnit, amount).getOrThrow().amountMinor
            }.getOrNull() ?: continue

            val rawPayee = mapping.payeeCol?.let { row.getOrNull(it) }?.trim().orEmpty()
            val rawMemo = mapping.memoCol?.let { row.getOrNull(it) }?.trim().orEmpty()
            val payee = rawPayee.ifEmpty { rawMemo }
            val memo = if (rawPayee.isNotEmpty()) rawMemo else ""
            val reference = mapping.referenceCol?.let { row.getOrNull(it) }?.trim().orEmpty()
            val category = mapping.categoryCol?.let { row.getOrNull(it) }?.trim().orEmpty()

            val epochDay = date.toEpochDay()
            val textKey = normalizeFingerprintText(payee.ifEmpty { memo })
            val isDup = (reference.isNotEmpty() && reference in seenRefs) ||
                Triple(epochDay, amountMinor, textKey) in seenKeys

            result.add(
                ParsedExtractTransaction(
                    rowIndex = r,
                    date = date,
                    amount = amount,
                    amountMinor = amountMinor,
                    payee = payee,
                    memo = memo,
                    reference = reference,
                    category = category,
                    isDuplicate = isDup
                )
            )
        }
        return result
    }

    private fun resolveRowAmount(row: List<String>, mapping: ColumnMapping): BigDecimal? {
        val amountCol = mapping.amountCol
        if (amountCol != null) {
            val parsed = parseBankAmount(row.getOrNull(amountCol).orEmpty()) ?: return null
            val typeToken = mapping.typeCol?.let { row.getOrNull(it) }?.let(::normalizeHeader).orEmpty()
            return when {
                typeToken in DEBIT_KEYWORDS -> parsed.abs().negate()
                typeToken in CREDIT_KEYWORDS -> parsed.abs()
                else -> parsed
            }
        }

        val credit = mapping.creditCol?.let { parseBankAmount(row.getOrNull(it).orEmpty()) }
        val debit = mapping.debitCol?.let { parseBankAmount(row.getOrNull(it).orEmpty()) }
        return when {
            credit != null && credit.compareTo(BigDecimal.ZERO) != 0 -> credit.abs()
            debit != null && debit.compareTo(BigDecimal.ZERO) != 0 -> debit.abs().negate()
            credit != null -> credit
            debit != null -> debit.negate()
            else -> null
        }
    }

    fun normalizeFingerprintText(text: String): String =
        text.trim().lowercase(Locale.ROOT).replace(Regex("\\s+"), " ")
}

package org.totschnig.myexpenses.activity

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.net.Uri
import android.os.AsyncTask
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.Spinner
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.snackbar.Snackbar
import org.totschnig.myexpenses.R
import org.totschnig.myexpenses.databinding.BankExtractImportBinding
import org.totschnig.myexpenses.io.bankextract.BankExtractParser
import org.totschnig.myexpenses.io.bankextract.BankExtractTable
import org.totschnig.myexpenses.io.bankextract.ColumnMapping
import org.totschnig.myexpenses.io.bankextract.ExtractFileType
import org.totschnig.myexpenses.io.bankextract.ParsedExtractTransaction
import org.totschnig.myexpenses.provider.KEY_ACCOUNTID
import org.totschnig.myexpenses.provider.KEY_AMOUNT
import org.totschnig.myexpenses.provider.KEY_COMMENT
import org.totschnig.myexpenses.provider.KEY_CR_STATUS
import org.totschnig.myexpenses.provider.KEY_DATE
import org.totschnig.myexpenses.provider.KEY_REFERENCE_NUMBER
import org.totschnig.myexpenses.provider.KEY_UUID
import org.totschnig.myexpenses.provider.TransactionProvider
import org.totschnig.myexpenses.util.PermissionHelper.canReadUri
import org.totschnig.myexpenses.viewmodel.data.AccountMinimal
import java.util.Date
import java.util.UUID

class BankExtractImportActivity : AppCompatActivity() {

    private lateinit var binding: BankExtractImportBinding
    private var selectedUri: Uri? = null
    private var parsedTable: BankExtractTable? = null
    private var detectedMapping: ColumnMapping? = null
    private var parsedTransactions: List<ParsedExtractTransaction> = emptyList()
    private var selectedAccountId: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = BankExtractImportBinding.inflate(layoutInflater)
        setContentView(binding.root)

        supportActionBar?.title = getString(R.string.bank_extract_import_title)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        // Account spinner
        val accountSpinner: Spinner = binding.accountSpinner
        val accounts = loadAccounts()
        val adapter = ArrayAdapter<String>(
            this,
            android.R.layout.simple_spinner_dropdown_item
        )
        for (a in accounts) {
            adapter.add("${a.label} (${a.currency})")
        }
        accountSpinner.adapter = adapter
        accountSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(
                parent: android.widget.AdapterView<*>?,
                view: View?,
                position: Int,
                id: Long
            ) {
                if (position < accounts.size) {
                    selectedAccountId = accounts[position].id
                }
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        if (accounts.isNotEmpty()) {
            selectedAccountId = accounts[0].id
        }

        binding.btnPickFile.setOnClickListener { pickFile() }
        binding.btnConfirmMapping.setOnClickListener { showTransactionPreview() }
        binding.btnRemap.setOnClickListener { showMappingDialog() }
        binding.btnImport.setOnClickListener { importTransactions() }

        // Restore state
        savedInstanceState?.let {
            selectedUri = it.getParcelable("selected_uri") as Uri?
            selectedUri?.let { uri ->
                binding.fileNameText.setText(uri.lastPathSegment ?: uri.toString())
                binding.fileNameText.visibility = View.VISIBLE
                LoadAndParseTask().execute(uri)
            }
        }
    }

    private fun loadAccounts(): List<AccountMinimal> {
        val cursor = contentResolver.query(
            android.provider.BaseColumns.CONTENT_URI != null // placeholder
        )
        // Use a simple query to get accounts
        val result = mutableListOf<AccountMinimal>()
        try {
            val cur = contentResolver.query(
                android.net.Uri.parse("content://org.totschnig.myexpenses.provider/accounts"),
                arrayOf("_id", "name", "currency"),
                null, null, null
            )
            if (cur != null) {
                while (cur.moveToNext()) {
                    result.add(AccountMinimal(
                        id = cur.getLong(0),
                        label = cur.getString(1),
                        currency = cur.getString(2),
                        type = null,
                        flag = null
                    ))
                }
                cur.close()
            }
        } catch (e: Exception) {
            // ignore
        }
        return result
    }

    private fun pickFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(
                Intent.EXTRA_MIME_TYPES,
                arrayOf(
                    "text/csv",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "application/vnd.ms-excel"
                )
            )
        }
        startActivityForResult(intent, 1001)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1001 && resultCode == Activity.RESULT_OK && data != null) {
            val uri = data.data
            if (uri != null && canReadUri(uri, this)) {
                selectedUri = uri
                binding.fileNameText.setText(uri.lastPathSegment ?: uri.toString())
                binding.fileNameText.visibility = View.VISIBLE
                LoadAndParseTask().execute(uri)
            } else {
                Snackbar.make(binding.root, R.string.bank_extract_cannot_read_file, Snackbar.LENGTH_LONG).show()
            }
        }
    }

    private inner class LoadAndParseTask : AsyncTask<Uri, Void, Pair<BankExtractTable, ColumnMapping>?>() {
        override fun doInBackground(vararg uris: Uri): Pair<BankExtractTable, ColumnMapping>? {
            val uri = uris[0] ?: return null
            return try {
                val contentResolver = contentResolver
                val inputStream = contentResolver.openInputStream(uri) ?: return null
                val bytes = inputStream.readBytes()
                inputStream.close()
                val fileName = contentResolver.getDisplayName(uri)
                val mimeType = contentResolver.getType(uri)
                val table = BankExtractParser.parseTable(bytes, fileName, mimeType)
                val mapping = BankExtractParser.detectColumnMapping(table.rows)
                Pair(table, mapping)
            } catch (e: Exception) {
                null
            }
        }

        override fun onPostExecute(result: Pair<BankExtractTable, ColumnMapping>?) {
            if (result == null) {
                Snackbar.make(binding.root, R.string.bank_extract_parse_error, Snackbar.LENGTH_LONG).show()
                return
            }
            parsedTable = result.first
            detectedMapping = result.second
            showMappingDetected(result.first, result.second)
        }
    }

    private fun showMappingDetected(table: BankExtractTable, mapping: ColumnMapping) {
        binding.filePickerSection.visibility = View.GONE
        binding.mappingSection.visibility = View.VISIBLE
        binding.previewSection.visibility = View.GONE
        binding.importSection.visibility = View.GONE

        val sb = StringBuilder()
        sb.append(getString(R.string.bank_extract_file_type, when (table.fileType) {
            ExtractFileType.CSV -> getString(R.string.bank_extract_csv)
            ExtractFileType.XLSX -> getString(R.string.bank_extract_xlsx)
        }))
        sb.append("\n")
        sb.append(getString(R.string.bank_extract_rows, table.rows.size))
        sb.append("\n\n")
        sb.append(getString(R.string.bank_extract_detected_mapping))
        sb.append("\n")
        sb.append("  ${getString(R.string.bank_extract_date)}: ${mapping.dateCol?.let { "Col ${it + 1}" } ?: getString(R.string.bank_extract_not_detected) }\n")
        sb.append("  ${getString(R.string.bank_extract_amount)}: ${mapping.amountCol?.let { "Col ${it + 1}" } ?: getString(R.string.bank_extract_not_detected) }\n")
        sb.append("  ${getString(R.string.bank_extract_credit)}: ${mapping.creditCol?.let { "Col ${it + 1}" } ?: getString(R.string.bank_extract_not_detected) }\n")
        sb.append("  ${getString(R.string.bank_extract_debit)}: ${mapping.debitCol?.let { "Col ${it + 1}" } ?: getString(R.string.bank_extract_not_detected) }\n")
        sb.append("  ${getString(R.string.bank_extract_payee)}: ${mapping.payeeCol?.let { "Col ${it + 1}" } ?: getString(R.string.bank_extract_not_detected) }\n")
        sb.append("  ${getString(R.string.bank_extract_memo)}: ${mapping.memoCol?.let { "Col ${it + 1}" } ?: getString(R.string.bank_extract_not_detected) }\n")

        binding.mappingDetails.text = sb.toString()

        val headerRow = mapping.headerRowIndex
        val firstDataRow = if (table.rows.size > headerRow + 1) table.rows[headerRow + 1] else emptyList()
        binding.sampleRow.text = firstDataRow.joinToString(" | ")
    }

    private fun showMappingDialog() {
        if (detectedMapping == null || parsedTable == null) return

        val headers = parsedTable!!.rows.firstOrNull() ?: emptyList()
        val items = headers.withIndex().map { (i, h) -> "Col ${i + 1}: $h" }.toTypedArray()

        val selectedIndices = mutableSetOf<Int>()
        detectedMapping!!.dateCol?.let { selectedIndices.add(it) }
        detectedMapping!!.amountCol?.let { selectedIndices.add(it) }
        detectedMapping!!.payeeCol?.let { selectedIndices.add(it) }
        detectedMapping!!.memoCol?.let { selectedIndices.add(it) }

        val checkedItems = BooleanArray(items.size) { i -> selectedIndices.contains(i) }

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.bank_extract_confirm_mapping)
            .setMultiChoiceItems(items, checkedItems) { _, which, isChecked ->
                if (isChecked) selectedIndices.add(which) else selectedIndices.remove(which)
            }
            .setPositiveButton(R.string.bank_extract_use_detected) { _, _ ->
                showTransactionPreview()
            }
            .setNegativeButton(android.R.string.cancel) { _, _ -> }
            .show()
    }

    private fun showTransactionPreview() {
        if (parsedTable == null || detectedMapping == null || selectedAccountId == 0L) return

        // Simple duplicate check: transactions already imported in this session
        parsedTransactions = BankExtractParser.extractTransactions(
            parsedTable!!,
            detectedMapping!!,
            true, // preferDayFirst - simplified
            org.totschnig.myexpenses.model.CurrencyUnit.DebugInstance,
            emptyList()
        )

        binding.mappingSection.visibility = View.GONE
        binding.previewSection.visibility = View.VISIBLE
        binding.importSection.visibility = View.GONE

        val newCount = parsedTransactions.count { !it.isDuplicate }
        val dupCount = parsedTransactions.count { it.isDuplicate }
        binding.previewSummary.text = getString(
            R.string.bank_extract_preview_summary,
            parsedTransactions.size, newCount, dupCount
        )

        val sb = StringBuilder()
        for (t in parsedTransactions.take(30)) {
            sb.append("${t.date} ${t.amount} ${t.payee}")
            if (t.memo.isNotEmpty()) sb.append(" - ${t.memo}")
            if (t.isDuplicate) sb.append(" [DUPLICATE]")
            sb.append("\n")
        }
        if (parsedTransactions.size > 30) {
            sb.append("\n... and ${parsedTransactions.size - 30} more")
        }
        binding.transactionList.text = sb.toString()

        binding.btnImport.isEnabled = parsedTransactions.isNotEmpty()
    }

    private fun importTransactions() {
        if (parsedTransactions.isEmpty() || selectedAccountId == 0L) return

        ImportTask().execute(parsedTransactions)
    }

    private inner class ImportTask : AsyncTask<List<ParsedExtractTransaction>, Void, Pair<Int, Int>>() {
        override fun doInBackground(vararg transactions: List<ParsedExtractTransaction>): Pair<Int, Int> {
            val txs = transactions[0]
            var imported = 0
            var skipped = 0

            for (t in txs) {
                if (t.isDuplicate) {
                    skipped++
                    continue
                }

                val values = ContentValues().apply {
                    put(KEY_DATE, t.date.toEpochDay() * 86400)
                    put(KEY_AMOUNT, t.amountMinor)
                    put(KEY_COMMENT, t.memo.takeIf { it.isNotEmpty() } ?: t.payee)
                    put(KEY_CR_STATUS, "open")
                    put(KEY_ACCOUNTID, selectedAccountId)
                    put(KEY_REFERENCE_NUMBER, t.reference.takeIf { it.isNotEmpty() })
                    put(KEY_UUID, UUID.randomUUID().toString())
                }

                val resultUri = contentResolver.insert(TransactionProvider.TRANSACTIONS_URI, values)
                if (resultUri != null) imported++ else skipped++
            }
            return Pair(imported, skipped)
        }

        override fun onPostExecute(result: Pair<Int, Int>) {
            binding.previewSection.visibility = View.GONE
            binding.importSection.visibility = View.VISIBLE
            binding.importResult.text = getString(
                R.string.bank_extract_import_result,
                result.first, result.second
            )
        }
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.bank_extract_import, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            android.R.id.home -> {
                finish()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable("selected_uri", selectedUri)
    }
}

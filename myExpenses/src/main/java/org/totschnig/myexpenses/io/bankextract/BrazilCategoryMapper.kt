package org.totschnig.myexpenses.io.bankextract

import java.text.Normalizer
import java.util.Locale

/**
 * Maps Brazilian bank statement payees/memos to categories.
 *
 * Uses keyword matching against common Brazilian merchants and transaction descriptors
 * (e.g., "SUPERMERCADO", "POSTO", "FARMACIA", "UBER", "IFOOD").
 */
object BrazilCategoryMapper {

    private val CATEGORY_KEYWORDS = mapOf(
        "Supermercado" to listOf(
            "SUPERMERCADO", "MERCADO", "CARREFOUR", "EXTRA", "PÃO DE AÇÚCAR", "PAO DE ACUCAR",
            "GPA", "ATACADAO", "ATACADÃO", "ASSAI", "ASSAÍ", "HIPER", "HIPERMERCADO"
        ),
        "Farmácia" to listOf(
            "FARMACIA", "FARMACÊCIA", "FARMACIA SAO PAULO", "DROGARIA", "DROGASIL",
            "RAIA", "PACHECO", "NISSEI", "ONOFRE"
        ),
        "Combustível" to listOf(
            "POSTO", "PETROBRAS", "SHELL", "IVECO", "PIONEIRO", "RAIZEN", "BRASIL",
            "GASOLINA", "ETANOL", "DIESEL", "ÁLCOOL", "ALCOOL"
        ),
        "Transporte" to listOf(
            "UBER", "99", "TAXI", "TÁXI", "METRO", "METRÔ", "VEM", "MOBI", "LOCALIZA",
            "MOVEDICA", "GRANDE RIO", "VIAÇÃO", "VIAÇAO"
        ),
        "Restaurante" to listOf(
            "IFOOD", "RAPIDO", "RÁPIDO", "RESTAURANTE", "LANCHONETE", "PIZZA", "SUSHI",
            "MC DONALDS", "MCDONALDS", "BURGER KING", "SUBWAY", "GIRAFFAS", "OUTBACK"
        ),
        "Eletrônicos" to listOf(
            "AMERICANAS", "AMERICANAS.COM", "MAGAZINE LUIZA", "LIVRARIA", "SUBMARINO",
            "SHOPTIME", "EXTRA.COM", "WALMART", "TARGET", "BEST BUY", "KAZAN", "KAZAN.COM"
        ),
        "Vestuário" to listOf(
            "C&A", "RENNER", "RIACHUELO", "ZARA", "C&A", "HERING", "LEVIS", "LEVI'S",
            "NIKE", "ADIDAS", "PUMA", "MARISA", "LOJAS RENNER"
        ),
        "Salão de Beleza" to listOf(
            "SALAO", "SALÃO", "BELEZA", "CABELEIREIRO", "BARBEARIA", "MANICURE",
            "MAQUIAGEM", "DEPILACAO", "DEPILAÇÃO"
        ),
        "Academia" to listOf(
            "ACADEMIA", "SMART FIT", "BODYTECH", "ACADEMIA", "GYM", "FITNESS", "STUDIO"
        ),
        "Saúde" to listOf(
            "HOSPITAL", "CLINICA", "CLÍNICA", "LABORATORIO", "LABORATÓRIO", "DENTISTA",
            "MEDICO", "MÉDICO", "FISIOTERAPEUTA", "PSICOLOGO", "PSICÓLOGO"
        ),
        "Educação" to listOf(
            "ESCOLA", "FACULDADE", "UNIVERSIDADE", "CURSO", "LIVRARIA", "PAPELARIA",
            "MATRICULA", "MATRÍCULA", "MENSALIDADE"
        ),
        "Telefone e Internet" to listOf(
            "VIVO", "CLARO", "OI", "TIM", "NET", "SKY", "GVT", "TELEFONICA", "TELEFÔNICA",
            "INTERNET", "BANDA LARGA", "FIBRA"
        ),
        "Energia" to listOf(
            "CEMIG", "COPEL", "ELETROPAULO", "ENEL", "LIGHT", "CEMAR", "CEEE", "ENERGIA",
            "LUZ", "ELETRICIDADE"
        ),
        "Água e Esgoto" to listOf(
            "SABESP", "COPASA", "CEDAE", "CAESB", "SANEAMENTO", "AGUA", "ÁGUA", "ESGOTO"
        ),
        "Impostos" to listOf(
            "IPTU", "IPVA", "ISS", "ICMS", "IRPF", "IMPOSTO", "RECEITA FEDERAL",
            "SECRETARIA DA FAZENDA", "DETRAN", "DPVAT", "LICENCIAMENTO"
        ),
        "Banco" to listOf(
            "ITAU", "ITAÚ", "BRADESCO", "SANTANDER", "CAIXA", "BB", "BANCO DO BRASIL",
            "NUBANK", "NUBANK", "CIELO", "REDE", "GETNET", "STONE", "PAGSEGURO",
            "MERCADO PAGO", "PICPAY", "SAQUE", "DEPOSITO", "DEPÓSITO", "TRANSFERENCIA",
            "TRANSFERÊNCIA", "TED", "DOC", "PIX"
        ),
        "Lazer" to listOf(
            "CINEMA", "TEATRO", "SHOW", "ESPETACULO", "ESPECTÁCULO", "MUSEU", "PARQUE",
            "ZOologico", "ZOOLÓGICO", "ACQUARIO", "AQUÁRIO"
        ),
        "Vestuário Infantil" to listOf(
            "RIACHUELO BEBÊ", "RIACHUELO BEBE", "GAP", "CARTERS", "O CARTER", "PUC"
        ),
        "Pet Shop" to listOf(
            "PET SHOP", "PETSHOP", "PET", "COBASI", "PETZ", "VETERINARIO", "VETERINÁRIO",
            "CLINICA VETERINARIA", "CLÍNICA VETERINÁRIA"
        ),
        "Roupas e Calçados" to listOf(
            "SAPATILHA", "SAPATO", "CALÇADO", "CALCADO", "TENIS", "TÊNIS", "BOTA",
            "SANDALIA", "SANDÁLIA", "CHINELO", "CHINELO"
        )
    )

    private val categoryKeywords: List<Pair<String, List<List<String>>>> = CATEGORY_KEYWORDS.map { (category, keywords) ->
        category to keywords.map(::normalizedWords).filter { it.isNotEmpty() }
    }

    /**
     * Given a payee and memo, return the most likely category label in Brazilian Portuguese,
     * or null if no keyword matches.
     */
    fun mapCategory(payee: String?, memo: String?): String? {
        val textWords = normalizedWords(listOfNotNull(payee, memo).joinToString(" "))
        if (textWords.isEmpty()) return null

        for ((category, keywords) in categoryKeywords) {
            if (keywords.any { keyword -> textWords.containsSequence(keyword) }) {
                return category
            }
        }
        return null
    }

    private fun normalizedWords(value: String): List<String> = Normalizer
        .normalize(value.uppercase(Locale.ROOT), Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
        .split(Regex("[^A-Z0-9]+"))
        .filter(String::isNotEmpty)

    private fun List<String>.containsSequence(sequence: List<String>): Boolean =
        sequence.size <= size && windowed(sequence.size).any { it == sequence }
}

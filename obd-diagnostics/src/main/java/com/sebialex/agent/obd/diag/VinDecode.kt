package com.sebialex.agent.obd.diag

/**
 * Offline VIN decoding: world manufacturer identifier and model year from the standard
 * 17-character VIN. Pure Kotlin, no data files, no network — enough to stop asking
 * "which Duster exactly?" and to make part lookups precise.
 */
object VinDecode {

    /** Common WMI prefixes (first 3 chars) → make. Not exhaustive, but covers most of Europe/Asia. */
    private val wmi = mapOf(
        "UU1" to "Dacia (Romania)",
        "UU2" to "Dacia (Romania)",
        "VF1" to "Renault (France)",
        "VF3" to "Peugeot",
        "VF7" to "Citroën",
        "VS5" to "Seat",
        "VS6" to "Ford (Spain)",
        "VS7" to "Citroën (Spain)",
        "VSS" to "Seat",
        "VSK" to "Nissan (Spain)",
        "TMB" to "Škoda",
        "WAU" to "Audi",
        "WBA" to "BMW",
        "WBS" to "BMW M",
        "WDB" to "Mercedes-Benz",
        "WDD" to "Mercedes-Benz",
        "WDC" to "Mercedes-Benz (SUV)",
        "WVW" to "Volkswagen",
        "W0L" to "Opel",
        "W0V" to "Opel",
        "ZFA" to "Fiat",
        "ZAR" to "Alfa Romeo",
        "JTD" to "Toyota (Japan)",
        "JHM" to "Honda (Japan)",
        "KNA" to "Kia",
        "KMH" to "Hyundai",
        "X7L" to "Renault (Russia)",
        "X9F" to "Ford (Romania)",
    )

    /** The 30-character VIN year cycle (I, O, Q, U, Z are never used). */
    private const val CYCLE = "ABCDEFGHJKLMNPRSTVWXY123456789"

    /**
     * Human summary, e.g. "Dacia (Romania), model year 2010". The year code repeats every
     * 30 years, so [currentYear] disambiguates to the most recent interpretation.
     * Never throws.
     */
    fun decode(vinRaw: String, currentYear: Int = 2026): String {
        val vin = vinRaw.trim().uppercase().replace(" ", "")
        if (!vin.matches(Regex("^[A-HJ-NPR-Z0-9]{17}$"))) {
            return "VIN \"${vinRaw.take(24)}\" does not look like a valid 17-character VIN (I, O and Q are never used)."
        }
        val make = wmi[vin.take(3)] ?: "unknown maker (${vin.take(3)})"
        val yearChar = vin[9]
        val idx = CYCLE.indexOf(yearChar)
        // 1980 = 'A' ... 2000 = 'Y', 2001 = '1' ... 2009 = '9', then the cycle repeats.
        val firstYear = if (idx < 21) 1980 + idx else 2001 + (idx - 21)
        var year: Int? = null
        var candidate = firstYear
        while (candidate <= currentYear) {
            year = candidate
            candidate += 30
        }
        return buildString {
            append(make)
            if (year != null) append(", model year $year")
            append("\nVIN: $vin")
            append("\nWMI ${vin.take(3)}, plant code '${vin[10]}', serial ${vin.takeLast(6)}")
        }
    }
}

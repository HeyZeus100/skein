package app.skein.field.extrawork

/** One extracted value with the model's supporting quote and whether that quote really is in the note. */
data class SourcedField<T>(
    val value: T?,
    val quote: String?,
    val grounded: Boolean,
)

/** What the model extracted from [note]. Unapproved: a human has not looked at it yet. */
data class ExtraWorkDraft(
    val note: String,
    /** ISO date the note was written, yyyy-MM-dd. */
    val writtenOn: String,
    val requestedBy: SourcedField<String>,
    val approvedBy: SourcedField<String>,
    val relayedBy: SourcedField<String>,
    /** yyyy-MM-dd. */
    val requestedDate: SourcedField<String>,
    val location: SourcedField<String>,
    val amountUsd: SourcedField<Double>,
    val laborHours: SourcedField<Double>,
    val change: SourcedField<String>,
) {
    /** Names of fields that have a value but whose quote is missing or not found in the note. */
    val ungrounded: List<String>
        get() = fieldsByName().filter { (_, field) -> field.value != null && !field.grounded }.map { it.first }

    internal fun fieldsByName(): List<Pair<String, SourcedField<*>>> =
        listOf(
            FieldNames.REQUESTED_BY to requestedBy,
            FieldNames.APPROVED_BY to approvedBy,
            FieldNames.RELAYED_BY to relayedBy,
            FieldNames.REQUESTED_DATE to requestedDate,
            FieldNames.LOCATION to location,
            FieldNames.AMOUNT_USD to amountUsd,
            FieldNames.LABOR_HOURS to laborHours,
            FieldNames.CHANGE to change,
        )
}

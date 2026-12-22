package app.skein.field.extrawork

/** The snake_case names used in the model's JSON, `ungrounded`, `quotes` and `edited`. */
internal object FieldNames {
    const val REQUESTED_BY = "requested_by"
    const val APPROVED_BY = "approved_by"
    const val RELAYED_BY = "relayed_by"
    const val REQUESTED_DATE = "requested_date"
    const val LOCATION = "location"
    const val AMOUNT_USD = "amount_usd"
    const val LABOR_HOURS = "labor_hours"
    const val CHANGE = "change"

    /** Every field, in the order it is asked for and displayed. */
    val ALL =
        listOf(
            REQUESTED_BY,
            APPROVED_BY,
            RELAYED_BY,
            REQUESTED_DATE,
            LOCATION,
            AMOUNT_USD,
            LABOR_HOURS,
            CHANGE,
        )

    val NUMERIC = setOf(AMOUNT_USD, LABOR_HOURS)
}

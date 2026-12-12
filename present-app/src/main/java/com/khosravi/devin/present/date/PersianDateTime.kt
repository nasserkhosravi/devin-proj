package com.khosravi.devin.present.date

import io.github.nasserkhosravi.calendar.iranian.PersianCalendar
import java.util.Calendar
import java.util.Date

fun getPersianDateTimeFormatted(timestamp: Long): String {
    val persianCalendar = PersianCalendar.getInstance().createNewInstance(timestamp)
    val calendar = Calendar.getInstance().apply {
        time = Date(timestamp)
    }

    val dumbTime = DumbTime(
        calendar.get(Calendar.HOUR_OF_DAY),
        calendar.get(Calendar.MINUTE),
        calendar.get(Calendar.SECOND)
    )
    val dumbDate = DumbDate(persianCalendar.getYear(), persianCalendar.getMonth() + 1, persianCalendar.getDay())
    return "${DatePresent.getFormatted(dumbDate)} ${TimePresent.getFormatted(dumbTime)}"
}

package com.khosravi.devin.present.domain

import androidx.appcompat.app.AppCompatActivity

interface ClientLoginDialog {
    fun show(
        correctPassword: String,
        onCorrectPassword: (String) -> Unit,
        onWrongPassword: () -> Boolean,
    )

    fun interface Factory {
        fun create(activity: AppCompatActivity): ClientLoginDialog
    }
}

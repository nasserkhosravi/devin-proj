package com.khosravi.devin.present.ui

import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.platform.ComposeView
import com.khosravi.devin.present.domain.ClientLoginDialog
import com.khosravi.devin.present.uikit.theme.DevinTheme
import javax.inject.Inject

class ClientLoginDialogHost(private val activity: AppCompatActivity) : ClientLoginDialog {

    override fun show(
        correctPassword: String,
        onCorrectPassword: (String) -> Unit,
        onWrongPassword: () -> Boolean,
    ) {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        lateinit var composeView: ComposeView
        composeView = ComposeView(activity).apply {
            setContent {
                DevinTheme {
                    ClientLoginSheet(
                        correctPassword = correctPassword,
                        onCorrectPassword = onCorrectPassword,
                        onWrongPassword = onWrongPassword,
                        onDismissed = { root.removeView(composeView) }
                    )
                }
            }
        }
        root.addView(composeView)
    }
}

class ClientLoginDialogHostFactory @Inject constructor() : ClientLoginDialog.Factory {

    override fun create(activity: AppCompatActivity): ClientLoginDialog = ClientLoginDialogHost(activity)
}

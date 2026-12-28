package com.khosravi.devin.shake

import android.app.Application
import android.content.pm.ActivityInfo
import android.content.pm.PackageInfo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Which Devin App [DevinVerifier] lets a request through to. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DevinVerifierTest {

    private lateinit var app: Application
    private lateinit var verifier: DevinVerifier

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        verifier = DevinVerifier(app.packageManager)
    }

    @Test
    fun `Devin is not installed`() {
        assertEquals(DevinShakeEvent.REASON_DEVIN_NOT_INSTALLED, verifier.unavailableReason())
    }

    @Test
    fun `Devin is installed but older than session recording`() {
        installDevin()

        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableReason())
    }

    @Test
    fun `the session provider belongs to another app`() {
        installDevin()
        shadowOf(app.packageManager).addOrUpdateProvider(FakeDevinProvider.providerInfo("com.example.somewhere.else"))
        shadowOf(app.packageManager).addOrUpdateProvider(FakeDevinProvider.providerInfo(SessionContract.DEVIN_PACKAGE, "com.example.another"))
        addConsentScreen()

        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableReason())
    }

    @Test
    fun `Devin has the session provider but no consent screen`() {
        installDevin()
        shadowOf(app.packageManager).addOrUpdateProvider(FakeDevinProvider.providerInfo(SessionContract.DEVIN_PACKAGE))

        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableReason())
    }

    @Test
    fun `the consent screen is not exported`() {
        installDevin()
        shadowOf(app.packageManager).addOrUpdateProvider(FakeDevinProvider.providerInfo(SessionContract.DEVIN_PACKAGE))
        addConsentScreen { exported = false }

        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableReason())
    }

    @Test
    fun `the consent screen is disabled`() {
        installDevin()
        shadowOf(app.packageManager).addOrUpdateProvider(FakeDevinProvider.providerInfo(SessionContract.DEVIN_PACKAGE))
        addConsentScreen { enabled = false }

        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableReason())
    }

    @Test
    fun `the consent screen is protected by a permission`() {
        installDevin()
        shadowOf(app.packageManager).addOrUpdateProvider(FakeDevinProvider.providerInfo(SessionContract.DEVIN_PACKAGE))
        addConsentScreen { permission = "com.example.START_CONSENT_SCREEN" }

        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableReason())
    }

    @Test
    fun `Devin can take a session request`() {
        installDevin()
        shadowOf(app.packageManager).addOrUpdateProvider(FakeDevinProvider.providerInfo(SessionContract.DEVIN_PACKAGE))
        addConsentScreen()

        assertNull(verifier.unavailableReason())
        assertNull(verifier.unavailableForSessionCall())
    }

    @Test
    fun `session provider calls stay allowed when only the consent screen is missing or closed`() {
        installDevin()
        shadowOf(app.packageManager).addOrUpdateProvider(FakeDevinProvider.providerInfo(SessionContract.DEVIN_PACKAGE))

        // No consent screen at all: launch is blocked, provider state/cancel calls remain allowed.
        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableReason())
        assertNull(verifier.unavailableForSessionCall())

        addConsentScreen { enabled = false }
        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableReason())
        assertNull(verifier.unavailableForSessionCall())

        addConsentScreen { exported = false }
        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableReason())
        assertNull(verifier.unavailableForSessionCall())
    }

    @Test
    fun `session provider calls report missing Devin or missing provider`() {
        assertEquals(DevinShakeEvent.REASON_DEVIN_NOT_INSTALLED, verifier.unavailableForSessionCall())

        installDevin()
        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableForSessionCall())

        shadowOf(app.packageManager).addOrUpdateProvider(FakeDevinProvider.providerInfo("com.example.other"))
        assertEquals(DevinShakeEvent.REASON_DEVIN_OUTDATED, verifier.unavailableForSessionCall())
    }

    private fun installDevin() {
        shadowOf(app.packageManager).installPackage(PackageInfo().apply { packageName = SessionContract.DEVIN_PACKAGE })
    }

    /** Declares the consent screen as exported, as the Devin App does, unless [declaration] changes it. */
    private fun addConsentScreen(declaration: ActivityInfo.() -> Unit = {}) {
        shadowOf(app.packageManager).addOrUpdateActivity(
            ActivityInfo().apply {
                packageName = SessionContract.DEVIN_PACKAGE
                name = SessionContract.SESSION_ACTIVITY
                exported = true
                declaration()
            },
        )
    }
}

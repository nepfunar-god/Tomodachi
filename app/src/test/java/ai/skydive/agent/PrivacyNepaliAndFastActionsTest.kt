package ai.skydive.agent

import android.content.Context
import android.content.Intent
import android.provider.CalendarContract
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import ai.skydive.agent.brain.FastRoute
import ai.skydive.agent.brain.HybridJarvisBrain
import ai.skydive.agent.capabilities.InstantIntentRouter
import ai.skydive.agent.capabilities.NepaliAndFastActionsEngine
import ai.skydive.agent.control.OneTaskModelOverride
import ai.skydive.agent.core.AgentMode
import ai.skydive.agent.core.AgentPrefs
import ai.skydive.agent.core.JarvisPolicy
import ai.skydive.agent.security.SafetyFloorAndTaintGuard
import ai.skydive.agent.voice.SmartLocalBrain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PrivacyNepaliAndFastActionsTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @After
    fun tearDown() {
        AgentPrefs.setStrictOnDevicePrivacyEnabled(context, false)
    }

    @Test
    fun nepaliStopResumeSmallTalkAndAppAliasesWork() {
        assertTrue(SmartLocalBrain.isImmediateStopPhrase("ruka"))
        assertTrue(SmartLocalBrain.isImmediateStopPhrase("banda gara"))
        assertTrue(SmartLocalBrain.isImmediateStopPhrase("रुक"))
        assertTrue(SmartLocalBrain.isResumePhrase("suru gara"))
        assertTrue(SmartLocalBrain.isResumePhrase("सुरु गर"))

        assertNotNull(NepaliAndFastActionsEngine.tryNepaliSmallTalk(context, "kasto xau"))
        assertNotNull(NepaliAndFastActionsEngine.tryNepaliSmallTalk(context, "timro naam ke ho"))
        assertNotNull(NepaliAndFastActionsEngine.tryNepaliSmallTalk(context, "dhanyabad"))
        assertNotNull(NepaliAndFastActionsEngine.tryNepaliSmallTalk(context, "कस्तो छौ"))

        assertEquals("com.whatsapp", InstantIntentRouter.parseAction("WhatsApp khola")?.target)
        assertEquals("com.f1soft.esewa", InstantIntentRouter.parseAction("eSewa khola")?.target)
        assertEquals("com.khalti", InstantIntentRouter.parseAction("Khalti kholnu")?.target)
    }

    @Test
    fun offlineCurrencyAndSafeCalculatorWorkAccurately() {
        val ic = NepaliAndFastActionsEngine.tryOfflineCurrency("100 IC to NPR")
        assertNotNull(ic)
        assertTrue("Expected exact 160 NPR peg in $ic", ic!!.contains("160") && ic.contains("1.60 peg"))

        val usd = NepaliAndFastActionsEngine.tryOfflineCurrency("100 USD kati NPR hunxa")
        assertNotNull(usd)
        assertTrue(usd!!.contains("NPR"))

        val nprToInr = NepaliAndFastActionsEngine.tryOfflineCurrency("1600 NPR to INR")
        assertNotNull(nprToInr)
        assertTrue(nprToInr!!.contains("1,000"))

        val vat = NepaliAndFastActionsEngine.tryOfflineMath("2500 + 13%")
        assertNotNull(vat)
        assertTrue("Expected 2,825 in $vat", vat!!.contains("2,825"))

        val pct = NepaliAndFastActionsEngine.tryOfflineMath("18% of 4500")
        assertNotNull(pct)
        assertTrue("Expected 810 in $pct", pct!!.contains("810"))

        val expr = NepaliAndFastActionsEngine.tryOfflineMath("(450 * 4) / 2")
        assertNotNull(expr)
        assertTrue("Expected 900 in $expr", expr!!.contains("900"))

        // Must never hijack phone numbers or times
        assertEquals(null, NepaliAndFastActionsEngine.tryOfflineMath("9841234567"))
        assertEquals(null, NepaliAndFastActionsEngine.tryOfflineMath("6:30"))
    }

    @Test
    fun zeroAccessibilityIntentBuildersProduceValidAndroidIntents() {
        val nav = NepaliAndFastActionsEngine.buildMapsIntent("Thamel jane bato dekhau")
        assertNotNull(nav)
        assertEquals(Intent.ACTION_VIEW, nav!!.first.action)
        assertEquals("google.navigation", nav.first.data?.scheme)

        val geo = NepaliAndFastActionsEngine.buildMapsIntent("Pokhara ko map khola")
        assertNotNull(geo)
        assertEquals("geo", geo!!.first.data?.scheme)

        val wa = NepaliAndFastActionsEngine.buildWhatsAppDirectIntent("9841234567 ma whatsapp gara namaste")
        assertNotNull(wa)
        assertEquals("9779841234567", wa!!.second)
        assertTrue(wa.first.data.toString().startsWith("https://api.whatsapp.com/send?phone=9779841234567"))

        val dial = NepaliAndFastActionsEngine.buildDialerIntent("9841234567 dial gara")
        assertNotNull(dial)
        assertEquals(Intent.ACTION_DIAL, dial!!.first.action)

        val wifi = NepaliAndFastActionsEngine.buildSettingsPanelIntent("wifi settings khola")
        assertNotNull(wifi)
        assertEquals(Settings.ACTION_WIFI_SETTINGS, wifi!!.first.action)

        val cal = NepaliAndFastActionsEngine.buildCalendarInsertIntent("calendar ma Team Meeting bholi 10 am rakha")
        assertNotNull(cal)
        assertEquals(Intent.ACTION_INSERT, cal!!.first.action)
        assertEquals(CalendarContract.Events.CONTENT_URI, cal.first.data)
        assertEquals("team meeting", cal.second)
    }

    @Test
    fun privacyShieldBlocksCloudAndProtectsNepaliWalletsAndOtpScreens() {
        AgentPrefs.setStrictOnDevicePrivacyEnabled(context, true)
        assertTrue(FastRoute.isPrivacyShieldActive(context))
        assertFalse(FastRoute.online(context))
        assertFalse(FastRoute.preferNetwork(context, OneTaskModelOverride.CLOUD))
        assertFalse(FastRoute.preferNetwork(context, OneTaskModelOverride.AUTO))

        assertTrue(JarvisPolicy.protected(context, "com.f1soft.esewa"))
        assertTrue(JarvisPolicy.protected(context, "com.khalti"))
        assertTrue(JarvisPolicy.protected(context, "com.nabil.bank.app"))
        assertTrue(JarvisPolicy.protected(context, "com.imepay.wallet"))

        assertTrue(SafetyFloorAndTaintGuard.containsSensitivePaymentOrOtpScreen("Please enter eSewa MPIN to pay"))
        assertTrue(SafetyFloorAndTaintGuard.containsSensitivePaymentOrOtpScreen("Enter OTP sent to your phone"))
        assertFalse(SafetyFloorAndTaintGuard.containsSensitivePaymentOrOtpScreen("Hello welcome to weather app"))

        val redacted = SafetyFloorAndTaintGuard.sanitizeAndWrapUntrustedScreenText(
            "Your verification code is 482910 and MPIN: 1234",
            "com.android.messaging"
        )
        assertFalse(redacted.contains("482910"))
        assertFalse(redacted.contains("1234"))
        assertTrue(redacted.contains("[REDACTED_SECRET]"))

        val compact = HybridJarvisBrain.buildTurboCompactOnDevicePrompt(context, AgentMode.ACT)
        assertTrue(compact.contains("Tomodachi") && compact.contains("Nepali"))
    }
}

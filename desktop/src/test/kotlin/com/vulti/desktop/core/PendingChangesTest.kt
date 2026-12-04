// The review's lines for a held save: "New password" only for a password the
// login never had (APP-UI.md "Pending saves").
package com.vulti.desktop.core

import uniffi.vulti_ffi.Entry
import uniffi.vulti_ffi.PastPassword
import uniffi.vulti_ffi.PendingSave
import uniffi.vulti_ffi.SecondFactor
import kotlin.test.Test
import kotlin.test.assertEquals

class PendingChangesTest {
    private val bank = Entry("a", "bank.example", "alex", "three", "", true, 1u, 300u, false, null, null)
        .copy(passwordHistory = listOf(PastPassword("two", 200u), PastPassword("one", 100u)))

    private fun save(pw: String, at: ULong, editOf: String? = null, f: SecondFactor? = null) =
        PendingSave("p", "bank.example", "alex", pw, "", editOf, f, false, at, listOf("a"),
            changes = listOfNotNull("password", "second_factor".takeIf { f != null }))

    @Test
    fun saysNewOnlyForANewPassword() {
        assertEquals(listOf("alex", "New password"), pendingChanges(save("four", 250u), listOf(bank)))
        assertEquals(true, pendingChanges(save("one", 400u), listOf(bank))[1].startsWith("Earlier password, used until "))
        assertEquals(true, pendingChanges(save("four", 150u), listOf(bank))[1].startsWith("Older password, saved before the change on "))
        assertEquals(listOf("alex", "Other two-factor: Text message · +1 555 0100"),
            pendingChanges(save("three", 400u, "alex", SecondFactor("sms", "+1 555 0100")), listOf(bank)))
    }
}

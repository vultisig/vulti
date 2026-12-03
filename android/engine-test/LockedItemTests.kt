// Locked Add of a typed item (card, Wi-Fi, ...): into the main vault's inbox
// like a locked login Add, and an item entry at the next unlock.
// `run.sh item` runs only this.
import com.vulti.engine.*

fun lockedItemTest(net: LocalNet) {
    val hub = net.hub("Item Mac")
    val a = Device("Item A", net)
    val b = Device("Item B", net)
    check(setupVault(hub, a, b, "items"), "locked item: a vault on two devices")
    a.quick.locked() // no approval left over from the setup
    val before = a.vaults.unsyncedCount()
    val quickWrites = a.store.quickWrites
    check(throws<NotApprovedException> { a.quick.saveLockedItem("card", "Visa", mapOf("number" to "4111111111111111")) } &&
        a.vaults.unsyncedCount() == before, "locked item: Save needs the user check")
    check(throws<ProtocolException> { a.quick.saveLockedItem("boat", "Boat", mapOf("x" to "1")) }, "locked item: an unknown kind is refused")
    a.biometrics()
    val card = a.quick.saveLockedItem("card", " Visa ", mapOf("cardholder" to "Sam Rivera", "number" to "4111111111111111", "cvv" to "123", "pin" to ""), "travel card")
    check(throws<NotApprovedException> { a.quick.saveLockedItem("note", "Second", emptyMap(), "text") }, "locked item: one approval per save")
    a.biometrics()
    a.quick.saveLockedItem("wifi", "Home", mapOf("ssid" to "home-net", "password" to "wifi-pass"))
    check(card.item?.fields?.containsKey("pin") == false && card.host.isEmpty() && card.password.isEmpty() && !card.quick,
        "locked item: a proposal with no site, username, password or empty fields")
    check(a.vaults.unsyncedCount() == before + 2, "locked item: each save is an unsynced change")
    check(a.store.quickWrites == quickWrites, "locked item: the quick store is not touched")
    a.biometrics()
    val rows = a.quick.unsynced().changes.take(2).map { "${it.title}|${it.username}|${it.what}" }
    check(rows == listOf("Home||Added", "Visa||Added"), "locked item: listed by its title as Added: $rows")

    check(unlockBoth(a, b, "items"), "locked item: the next unlock")
    check(a.vaults.unsyncedCount() == 0, "locked item: the unlock took the items in: nothing unsynced")
    check(eventually { a.entries().any { it.item?.title == "Visa" } }, "locked item: the card reaches the open vault")
    val visa = a.entries().first { it.item?.title == "Visa" }
    check(visa.item?.kind == "card" && visa.item?.fields == mapOf("cardholder" to "Sam Rivera", "number" to "4111111111111111", "cvv" to "123") &&
        visa.notes == "travel card" && visa.host.isEmpty() && visa.password.isEmpty(),
        "locked item: an item entry with its fields (the CVV too) and notes")
    check(a.entries().any { it.item?.kind == "wifi" && it.item?.fields?.get("ssid") == "home-net" }, "locked item: the Wi-Fi too")
    check(eventually { b.entries().any { it.item?.title == "Visa" } }, "locked item: the other device gets it over the link")
    a.lock(); b.lock()
}

// Locked Add of a typed item (card, Wi-Fi, ...): into the main vault's inbox
// like a locked login Add, and an item entry at the next unlock. A locked
// card's photos: sealed with it, and listed by the card once it joins.
// Then, unlocked, a scanned ID's photos: kept, edited and deleted with it.
// `run.sh item` runs only this.
import com.vulti.engine.*
import uniffi.vulti_ffi.folderPath
import uniffi.vulti_ffi.itemPhotos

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
    // A locked scan keeps its photos: each a file save in Scans, before the card that lists them.
    val lockedFront = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 11); val lockedBack = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 12)
    check(throws<ProtocolException> { a.biometrics(); a.quick.saveLockedItem("wifi", "Cafe", mapOf("ssid" to "cafe"), "", listOf(lockedFront)) },
        "locked item: only a card or ID keeps photos")
    a.quick.locked()
    a.biometrics()
    val amex = a.quick.saveLockedItem("card", "", mapOf("cardholder" to "Sam Rivera", "number" to "378282246310005", Items.PHOTOS to "forged"),
        "", listOf(lockedFront, lockedBack))
    val amexShots = itemPhotos(amex.item!!)
    check(amexShots.size == 2 && a.vaults.unsyncedCount() == before + 5,
        "locked item: a locked card with two photos is three saves, the card listing two photos: $amexShots")

    check(unlockBoth(a, b, "items"), "locked item: the next unlock")
    check(a.vaults.unsyncedCount() == 0, "locked item: the unlock took the items in: nothing unsynced")
    check(eventually { a.entries().any { it.item?.title == "Visa" } }, "locked item: the card reaches the open vault")
    val visa = a.entries().first { it.item?.title == "Visa" }
    check(visa.item?.kind == "card" && visa.item?.fields == mapOf("cardholder" to "Sam Rivera", "number" to "4111111111111111", "cvv" to "123") &&
        visa.notes == "travel card" && visa.host.isEmpty() && visa.password.isEmpty(),
        "locked item: an item entry with its fields (the CVV too) and notes")
    check(a.entries().any { it.item?.kind == "wifi" && it.item?.fields?.get("ssid") == "home-net" }, "locked item: the Wi-Fi too")
    check(eventually { b.entries().any { it.item?.title == "Visa" } }, "locked item: the other device gets it over the link")
    val amexIn = a.entries().firstOrNull { it.item?.fields?.get("number") == "378282246310005" }
    val amexFiles = amexIn?.item?.let { itemPhotos(it) }.orEmpty().map { a.entry(it) }
    check(amexIn != null && amexFiles.size == 2 && amexFiles.all { it?.file?.folder == folderPath(Items.SCANS) && it.file?.label?.endsWith(" photo") == true } &&
        amexFiles.map { a.vault!!.readFile(it!!)!!.toList() } == listOf(lockedFront.toList(), lockedBack.toList()),
        "locked item: at unlock the card lists its two photos, file entries in Scans that open to the photos taken")

    // ---- a scanned ID keeps its photos (APP-PROTOCOL.md "Items", Photos) ----
    val front = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3); val back = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 4, 5, 6)
    val scanned = b.vault!!.saveItem(null, "identity", "", mapOf("document" to "Driver's licence", "number" to "D1234567",
        Items.PHOTOS to "forged"), "", emptyList(), listOf(front, back))
    val shots = itemPhotos(scanned.item!!)
    val shotFiles = shots.mapNotNull { id -> b.entry(id)?.file }
    check(shots.size == 2 && shotFiles.size == 2 && shotFiles.all { it.label == "Driver's licence photo" && it.folder == folderPath(Items.SCANS) } &&
        shots.map { b.vault!!.readFile(b.entry(it)!!)!!.toList() } == listOf(front.toList(), back.toList()),
        "item photos: each scan photo is a file entry in Scans, named after the item, listed by the item in order")
    check(b.vault!!.editItem(b.entry(scanned.id)!!, "Licence", mapOf("number" to "D7654321"), "").item!!.let { itemPhotos(it) == shots } &&
        eventually { a.entry(scanned.id)?.item?.let { itemPhotos(it) } == shots && shots.all { a.entry(it)?.file != null } },
        "item photos: an edit keeps the photos, and the item and its photos reach the other phone")
    val third = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 7)
    val kept = b.vault!!.saveItem(b.entry(scanned.id)!!, "identity", "Licence", mapOf("number" to "D7654321"), "", listOf(shots[0]), listOf(third))
    val now = itemPhotos(kept.item!!)
    check(now.size == 2 && now[0] == shots[0] && b.entry(now[1])?.file?.label == "Licence photo" &&
        b.entry(shots[1]) == null && eventually { a.entry(shots[1]) == null },
        "item photos: a photo removed on the form is deleted at Save; a new one is added after the kept ones")
    b.vault!!.delete(b.entry(scanned.id)!!)
    check(now.all { b.entry(it) == null } && eventually { a.entry(scanned.id) == null && now.all { a.entry(it) == null } },
        "item photos: deleting the item deletes its photos everywhere")

    a.lock(); b.lock()
}

// "Scan card" (docs/APP-UI.md "Cards, IDs, Wi-Fi, notes and SSH keys"): the
// parser of the text read off a card's front (Shared/Core/CardScan.swift).
// No camera, no network.
enum CardScanTest {
    static func run() {
        let front = CardScan.read(["MY BANK", "DEBIT", "4111 1111 1111 1111", "VALID", "THRU", "04/27", "JANE Q SMITH", "VISA"])
        check(front == CardScan.Found(cardholder: "JANE Q SMITH", number: "4111111111111111", expiry: "04/27"),
              "card scan: name, number and expiry from a card's front (\(front))")
        check(front.fields == ["cardholder": "JANE Q SMITH", "number": "4111111111111111", "expiry": "04/27"],
              "card scan: the card kind's field keys, and no CVV")

        check(CardScan.read(["4111 1111 1111 1112"]).number == nil, "card scan: a number failing the Luhn check is not a card number")
        check(CardScan.read(["3782 822463 10005"]).number == "378282246310005", "card scan: 15 digits (4-6-5)")
        check(CardScan.read(["5555 5555", "5555 4444"]).number == "5555555555554444", "card scan: a number read in two pieces")
        check(CardScan.read(["4111 1111 1111 1111 12/27"]).number == "4111111111111111", "card scan: the date after the number is not part of it")

        check(CardScan.read(["VALID FROM 01/22", "VALID THRU 09/2029"]).expiry == "09/29", "card scan: MM/YYYY by VALID THRU, as MM/YY")
        check(CardScan.read(["01/22   09/26"]).expiry == "09/26", "card scan: without a label, the later date")
        check(CardScan.read(["13/27", "00/25"]).expiry == nil, "card scan: month 01 to 12 only")

        check(CardScan.read(["MASTERCARD", "VALID THRU", "PLATINUM DEBIT"]).cardholder == nil,
              "card scan: network, label and card-type words are not a name")
        check(CardScan.read(["Jane Smith"]).cardholder == nil && CardScan.read(["JANE"]).cardholder == nil,
              "card scan: the name is two or more words in capitals")
        check(CardScan.read(["CVV 123", "SIGNATURE"]).isEmpty, "card scan: nothing read from a card's back")
        print("card scan: ok")
    }
}

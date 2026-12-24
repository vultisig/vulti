// Writes hosts.json: how a browser's URL parser (Node's, which follows the
// WHATWG URL standard) reads each of these hosts, or null when it refuses it.
// tests/hosts.rs holds the core's rule against it. Run: node hosts.mjs
import { writeFileSync } from "node:fs";
const hosts = [
  // names
  "bank.com", "WWW.Bank.COM", "login.bank.co.uk", "bank.com.", "bank.com..", ".bank.com", "a..b.com", "localhost",
  "intranet", "nas.local", "a.b.corp", "alice.github.io", "github.io", "co.uk", "tramites.gob.mx", "evil.gob.mx",
  "a.xn--55qx5d.cn", "b.xn--55qx5d.cn", "-a-.com", "ab--c.com", "163.com", "a.163", "360.cn", "1.2.3.4.com",
  "bank.com.evil.net", "xn--bcher-kva.example", "XN--Bcher-KVA.example", "xn--a.com",
  // Unicode, percent-encoding, look-alikes
  "bücher.example", "ＢＡＮＫ.com", "bank。com", "b%61nk.com", "ba\u00adnk.com", "b\u0430nk.com", "\u212aiosk.com", "faß.de",
  "%31.2.3.4", "１.2.3.4",
  // other characters
  "a_b.com", "my_app.bank.com", "a'b.com", "a*b.com", "bank com", "bank.com:8443", "jo@bank.com", "bank.com/x", "bank.com%2f.evil.net",
  "bank.com\\.evil.net", "bank.com#.evil.net", "bank.com?.evil.net",
  // IPv4
  "10.0.0.1", "10.0.0.01", "5.5.0.01", "010.0.0.1", "192.168.010.5", "127.1", "0x7f.1", "0X7F.0.0.1", "0x7f.0x0.0x0.0x1",
  "192.168.257", "1.0xffffff", "1.0x1000000", "0x.0x", "0x.1", "1.2.3.4.", "1.2.3.4..", "1.2.3.", "256.1.1.1", "1.256.1.1",
  "1.2.3.256", "1.2.65535", "1.2.65536", "1.16777215", "1.16777216", "1.2.3.4.5", "1.2.3.08", "1.2.3.0x", "1.2.3.0xg", "1..2",
  "foo.123", "foo.0x10", "foo.0x", "foo.0x1g", "nas.server.01", "a.0xfffffffff", "1.99999999999999999999999", "+1.2", "1.+2", "1.-2",
  "2130706433", "0x7f000001", "017700000001", "163", "0", "4294967296",
  // IPv6
  "[::1]", "[0:0:0:0:0:0:0:1]", "[0000:0::0001]", "[2001:DB8::1]", "[2001:db8:0:0:1:0:0:1]", "[::ffff:1.2.3.4]", "[::ffff:102:304]",
  "[::1.2.3.4]", "[fe80::1%eth0]", "[fe80::1%25eth0]", "[::1.2.3]", "[::01.2.3.4]", "[::256.1.1.1]", "[1::2::3]", "[1:2:3:4:5:6:7::]",
  "[1:2:3:4:5:6:7:8:9]", "[12345::]", "[::1", "::1", "[1.2.3.4]", "[]",
];
const read = (h) => {
  try {
    const u = new URL("https://" + h + "/");
    return u.pathname === "/" && !u.username && !u.port && !u.hash && !u.search ? u.hostname : null;
  } catch {
    return null;
  }
};
writeFileSync(new URL("hosts.json", import.meta.url), JSON.stringify(Object.fromEntries(hosts.map((h) => [h, read(h)])), null, 1) + "\n");

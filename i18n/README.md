# The apps' languages

`words/<language>.json` maps the English text, exactly as it stands in the code, to
its translation. One entry serves every app. `words/en.json` holds only the English
plural forms.

    python3 scripts/i18n.py            write each platform's own files
    python3 scripts/i18n.py check      fail if a text is missing, unused or broken
    python3 scripts/i18n.py list ext   an area's English text

After changing any text the user sees: add it to all ten files, run the
script, and commit the generated files with it. Changed English is a new entry.

The translations are machine-made. No native speaker has checked them.

## In the code

- `tr("Get: {0}", host)`: `{0}`, `{1}` are values. Write the whole sentence;
  never join translated halves, since word order differs.
- `trn(n, "{0} logins")`: a count. `{0}` is the number, and each language
  gives its own forms (Polish: 1 konto, 2 konta, 5 kont).
- One English word with two meanings gets a context: `tr("Back||of a card")`.
  Only the part before `||` is ever shown.
- Kotlin (`engine/Words.kt`) has the same `tr` and `trn`. `shown("…")` marks
  English text that is translated later, where it is shown, by `say(text)`:
  an enum's label, an exception's message. `core.json` lists the lines the Rust
  core returns ready-made; they go through `say` too.
- Swift (`apple/Shared/Core/Words.swift`) has all four too, with `{0}` and
  never `\(…)` inside the text. An enum's raw value that is shown by `say` has
  `// shown` after it, so the script finds it. Text made for another device, the
  browser extension or an AI agent is made inside `Words.inEnglish { … }`.
- What iOS and macOS ask permission with stands in English in
  `apple/project.yml`; the script writes the `InfoPlist.strings` of each
  language from it. Run `xcodegen generate` before the script when one changes,
  and after it when a file is new.
- Extension worker (`background.js`): `shown("…")` marks English text that the
  popup translates when it shows it.
- Text that is compared, stored or sent to another device stays as it is and
  is never passed through `tr` before that.

## The words

One word for one thing, in every app. The picture is the key and the QR is the
code; never swap them.

| English | de | es | fr | it | ja | ko | nl | pl | pt-BR | zh-Hans |
|---|---|---|---|---|---|---|---|---|---|---|
| Get | Abrufen | Obtener | Obtenir | Ottieni | 取得 | 가져오기 | Haal op | Pobierz | Obter | 获取 |
| Add | Hinzufügen | Añadir | Ajouter | Aggiungi | 追加 | 추가 | Voeg toe | Dodaj | Adicionar | 添加 |
| Fill | Ausfüllen | Rellenar | Remplir | Compila | 入力 | 채우기 | Vul in | Wypełnij | Preencher | 填充 |
| login | Login | acceso | identifiant | accesso | ログイン情報 | 로그인 정보 | login | konto | login | 登录信息 |
| vault | Tresor | bóveda | coffre | cassaforte | 保管庫 | 보관함 | kluis | sejf | cofre | 保险库 |
| unlock | entsperren | desbloquear | déverrouiller | sbloccare | ロック解除 | 잠금 해제 | ontgrendelen | odblokować | desbloquear | 解锁 |
| key (picture) | Schlüssel | llave | clé | chiave | キー | 키 | sleutel | klucz | chave | 密钥 |
| code (QR) | Code | código | code | codice | コード | 코드 | code | kod | código | 二维码 |
| address the user as | du | tú | vous | tu | です・ます | 하세요 | je | impersonal | você | neutral |

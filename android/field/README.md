# AXEN Site Measure, the field app (ADR-S111)

The app of the people who measure stairs, landings and skirting on site. It works offline and sends its jobs to
**Sales → Site Measurements** in the ERP. Decisions: [`ADR-S111`](../../docs/adr/ADR-S111-field-measurements.md).

```bash
cd android
./gradlew :field:testDebugUnitTest :field:lintDebug     # arithmetic, sending, offline limit, screens
./gradlew :field:connectedDebugAndroidTest              # needs an emulator or phone: Keystore and SQLCipher
./gradlew :field:assembleDebug
FIELD_KEYSTORE_FILE=… FIELD_KEYSTORE_PASSWORD=… FIELD_KEY_ALIAS=… FIELD_KEY_PASSWORD=… \
  ./gradlew :field:assembleRelease -Pfield.serverUrl=https://erp.example.com/api/v1
```

`field.serverUrl` only fills in the address on the sign-in form. Release builds take HTTPS addresses with a public certificate
only. The operator needs a role with `sales:measurement:read` and `:write` (template "Field Operator").

| Where | What |
|---|---|
| `data/Measure.kt`, `Job.kt` | Rows, totals and checks; the same rules as `MeasurementMath` on the server |
| `data/Sync.kt` | Sending, receiving, lost answers, conflicts, a blocked phone |
| `data/Phone.kt`, `Contact.kt` | Person, session, days offline |
| `data/Vault.kt`, `Store.kt` | Keystore key, encrypted database and photos |

Texts are in English, Amharic and Arabic. Group names and row labels stay in English: the office and the parser read them.

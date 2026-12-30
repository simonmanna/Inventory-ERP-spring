# AXEN Item Check, the test app of ADR-S114

It answers one question before anything is built into the till: can a phone tell that a scanned barcode does not belong to
the item in front of the camera? Decisions and pass marks: [`ADR-S114`](../../docs/adr/ADR-S114-item-check.md).

The app knows no server, shares no code with the till and has no right to use the internet. It ends with the trial.

```bash
cd android
./gradlew :itemcheck:testDebugUnitTest :itemcheck:lintRelease      # words, sizes, list, verdict, pass marks, storage, screens
./gradlew :itemcheck:connectedDebugAndroidTest -Pitemcheck.abis=x86_64   # needs an emulator: real readers and models
./gradlew :itemcheck:assembleRelease                               # the app, signed with the machine's debug key
```

The first build downloads two image models (46 MB) and checks them by SHA-256; they are not in the repository. GitHub builds the
app too: workflow **Item check**, artifact `axen-item-check`. Before it goes on a phone it is signed again with a key that stays
the same, so that a later version installs over it and keeps the photos.

## The trial

1. **Item list**: open a CSV file with the columns `code,name,barcode,price`, the names of the ERP's product import.
2. **Take photos**: scan the item's own barcode; the first photo is taken at the beep, the app asks for seven more.
3. **Test**: 200 normal scans, 60 with a barcode taped on another item, 20 with the barcode of another size. When the app cannot tell,
   it asks for the front once, and both photos decide together.
4. **Result**: the pass marks; *Share* makes a file with tables, all details and, if wanted, the photos.
5. **This phone as the till's scanner**: whether the phone may act as a Bluetooth hand scanner for a till in the browser.

`new-barcodes.csv` holds the barcodes the list did not have, as `code,barcode`. The import on the ERP's product page takes it as it is
and can only fill in the barcode of a product that exists. Items added by hand in the app are not in it.

| Where | What |
|---|---|
| `core/` | Plain Kotlin without Android: words and sizes of a label, item list, verdict, pass marks |
| `eyes/` | Label reader, barcode reader and image models |
| `Bench.kt` | Learning from photos and judging a scan, apart from the screens |
| `data/` | What is kept on the phone, and the file to share |
| `till/` | The phone as a Bluetooth keyboard |

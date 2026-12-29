# ADR-S114 — A scanned barcode must belong to the item in front of the camera

- Status: **step 0 (the proof) approved** (owner, 2026-12-29) and built as a test app. Steps 1 to 6 are planned, not approved for
  building: they start only when the proof has passed
- Extension: no NestJS counterpart. Step 0 adds one Android module; no route, table, permission or existing app changes
- Migrations: none in step 0
- App: [`android/itemcheck`](../../android/itemcheck/README.md), **AXEN Item Check**

## Context

A till believes the barcode. Whoever sticks the barcode of a bottle of water on a bottle of whisky pays, or lets a friend pay, the
price of water, and the stock count shows it weeks later. The phone that reads the barcode has the item in front of its camera at
that moment, so it can compare the two.

Nobody can say from a desk whether this works well enough in a shop: the look of a hand-held bottle, the light, the phone and the
shop's own items decide. A check that cries wolf is switched off within a week. So the proof comes first, apart from the till.

## Decision

1. **The check runs on the phone.** No connection, no fee per scan, no outside service. The test app has no right to use the
   internet at all; the readers' usage reports have nowhere to go.
2. **Two witnesses.** *Look*: an image model turns a photo into a row of numbers; two photos of one item give rows that point the same
   way. *Words*: what the label reader finds, each word weighted by how few items carry it, one wrong letter forgiven.
3. **The lead decides, not the likeness.** How much more the photo is like the item of the barcode than like the nearest other item.
   A clear lead *fits*, a clear deficit *does not fit*, between them it is *unclear*. The app never says "whisky" on its own; it says
   that the barcode and the item do not go together, and what the item looks like.
4. **The scan is not held up.** The picture in which the barcode was read is the one that is judged, as soon as the item is held still:
   there is no second photo to wait for, and it shows what was scanned even when the hand is already moving on. When the look alone
   leads by far, the item is let through before a word is read, because reading takes most of the time. The words are read all the
   same and can still take that back.
5. **In doubt it asks for the front, once, and both photos decide together.** At the beep the camera sees whatever side the barcode is
   on, so only a wide gap counts as proof there; two photos say more, and a smaller gap is enough. A till would ask only after a cheap
   barcode; the trial asks after every unclear scan, to learn more from the same number of scans.
6. **Words on the barcode's own sticker do not count.** A label printed for the water says "water".
7. **Two sizes of one item are one item to the camera.** Only a printed "750 ml" tells them apart. The trial measures this separately,
   without a pass mark.
8. **A new item needs photos, never training.** Eight guided photos in the shop. Photos are taught on purpose by a person; the app
   never learns from scans, or somebody could teach it that whisky is water.
9. **Two image models are compared in every scan**, MobileNetV3-large and DINOv2-small. The person waits for the first only: on public
   photos it was as good as the other and about five times as quick.
10. **The limits were chosen on public photos before the trial** and are not touched while it runs. Every photo, word and number of the
    trial is kept, so that another rule can be tried on the same scans afterwards.
11. **Nothing is lost and nothing is counted twice.** Photos and scans are appended to plain files; a scan made by mistake is taken
    back, not deleted.

## The proof

The owner takes eight photos of each item, then makes 200 normal scans and 60 with a barcode taped on another item.

| Pass mark | Counted how |
|---|---|
| At least 57 of 60 swaps found | the last answer of the scan, after the front was shown if the app asked for it |
| At most 2 false alarms in 200 normal scans | the last answer |
| At most 20 unclear in 200 normal scans | the **first** answer, also when the front cleared it up: each one holds up the cashier |
| Answer within 1 second | from the beep to the answer, in 95 of 100 scans, with the phone in flight mode |

Not passed means another method or no feature. Also tried: whether the phone may act as a Bluetooth hand scanner, because the
shop's tills run in a browser.

## What public photos showed

Before the trial, the app's own code judged 1,921 photos of 199 drinks that people had uploaded to Open Food Facts (CC BY-SA; none of
them is in this repository). An emulated phone read them. A shop was 68 of these drinks drawn at random. Each photo of a barcode side
was a scan: once with its own barcode, eight times with another drink's. The app had been taught with the remaining photos, and one of
them that shows no barcode stood in for the front.

| Per 100 scans, MobileNetV3-large | Taught with all other photos | Only with photos of other visits | Pass mark |
|---|---|---|---|
| Swaps found | 97.3 | 96.2 | at least 95 |
| Swaps let through as fitting | 0.6 | 0.8 | |
| False alarms | 0.6 | 1.0 | at most 1 |
| Unclear at the first look | 7.1 | 9.8 | at most 10 |
| Right barcode, answered by the look alone | 57 | 49 | |
| Found when the barcode is that of the drink that looks most alike | 77 | 70 | |

DINOv2-small found 96.5 and 95.3 of 100 swaps with 0.5 and 0.6 false alarms, and took more than five times as long for a look.

- **It is no proof for the shop.** The limits were chosen on these same photos, so the figures look better than they are. Strangers'
  photos of all kinds should be harder than eight guided ones, which works the other way. Only the trial can say.
- **Look-alikes are the weak spot.** Two kinds of one brand in nearly the same bottle are told apart in three of four cases. Water on
  whisky is not that case.
- **Time is open.** Reading the words took the emulated phone 1.0 s in the middle and 3.5 s in the slowest twentieth of the photos; a
  look took 0.03 s with MobileNetV3 and 0.18 s with DINOv2. Smaller photos were read hardly faster and lost sizes such as "750 ml".
  The trial keeps the time of each part, so that another order of work can be tried on the same scans.

## Libraries and models

New in this module only. The till and the field app do not get them with step 0.

| What | Version | Licence | Note |
|---|---|---|---|
| ONNX Runtime for Android | 1.32.0 | MIT | runs the image models; already the runtime of the edge box |
| ML Kit text recognition, bundled | 16.0.1 | Google's ML Kit terms | Latin letters only; Arabic labels are not read |
| ML Kit barcode scanning, bundled | 17.3.0 | Google's ML Kit terms | already in the till app |
| DINOv2-small, 8-bit | `onnx-community/dinov2-small`, commit `8b1f705a` | Apache-2.0 (Meta's original) | the conversion names no licence of its own |
| MobileNetV3-large `ra_in1k` | `onnx-community/mobilenetv3_large_100.ra_in1k`, commit `ded3e24c` | Apache-2.0 (timm's original) | the same; trained on ImageNet-1k |

The models are fetched at build time from these versions and checked by SHA-256. No person has cleared the licences of the
weights and of the pictures they were trained on yet. That is needed before a customer gets them, not for this trial.

## What it cannot do

- See an item that is never scanned, or prove theft. The record says "does not match".
- Tell sizes apart without a readable print.
- Look for people: no faces are searched for. Photos of the trial stay on the phone until its owner shares them.

## Later steps

1 photos on the server and a switch per company · 2 silent check in the shop · 3 red window and manager's PIN from a price
difference on · 4 mismatches in AI Operations · 5 swaps suspected from stock counts · 6 items without a barcode. Each is a pull
request of its own and extends this ADR.

# Device safety

QuietFrames is experimental software provided without warranty. Its Bluetooth and Wi-Fi
operations can affect real hardware and media stored on the glasses. Coverage is limited to
one tested CY01 unit. See the [Apache-2.0 warranty disclaimer](LICENSE).

## Command allow-list

Use only commands explicitly allow-listed for the confirmed CY01 service and characteristics.
Serialize and bound writes, and keep their outcome observable. Begin development with a fixture
or a fake transport.

The published command set excludes device and factory resets, unbind, DFU, OTA, firmware and
arbitrary writes. Those operations can erase state, break pairing or leave the unit unusable.
The separately scoped Wi-Fi Direct reset is part of transfer teardown.

## Full-resolution Wi-Fi import

**A full-resolution import may clear the glasses' entire album, even though it fetches only one
file.** In a live session the glasses reported an empty album after the one photo it held was
fetched. Loss of a larger album is an inference from that observation. Back up the media you
want to keep before trying an import.

- The BLE session issues one `Cy01TransferCapability` per session. It permits each exact
  allow-listed transfer frame at most once, in forward order.
- To qualify for an import permit, run the album safety test under App settings → Developer
  tools → Open Lab → Media and session experiments. It enters Wi-Fi transfer mode and reads
  the file list without downloading. Any media on the glasses may be cleared during the test,
  so keep only one expendable photo.
- The album safety test runs once per app install. Restart QuietFrames after the test and before
  importing so the import can use its own single-use transfer capability. In Android app settings,
  force stop QuietFrames, then reopen it.
- A fresh count must show exactly one photo, zero videos and zero recordings. The transfer
  listing must contain one JPEG, and the app fetches at most that one file.
- The user must explicitly acknowledge the risk of losing the album.
- An unused, durable permit for that device is required and consumed for the import.
- Both the test and the import wait for the transfer exit reply and a settling period before
  sending the Wi-Fi Direct reset. If the reply does not arrive, the reset is withheld.
- If the glasses stop responding or remain in transfer mode after a failed or cancelled transfer,
  power-cycle them (turn them off and on).

## Known risks

Full-resolution Wi-Fi import is an **early feature**. The likelihoods below are review estimates
based on limited hardware evidence and offline tests.

1. **Permanent loss of the whole glasses album.** Likelihood is high if you ignore the one-photo
   requirement or the firmware reports the wrong counts. It is low when the guards hold (a fresh
   count of one photo, zero videos and zero recordings, plus a listing of exactly one JPEG). One
   tested unit reported an empty album after its sole photo was fetched. What happens to a larger
   album remains unverified. Back up anything you want to keep and leave only one expendable photo
   before running the album safety test or importing.
2. **Different firmware can fail or leave the glasses in transfer mode.** Likelihood is medium
   across seller batches or firmware versions. The current entry-reply check has only been tested
   offline. The app can stop if the count or entry reply is missing or unrecognized, or withhold
   the reset if the glasses fail to confirm exit. The glasses could enter transfer mode despite
   an unrecognized reply and then ignore the exit request. Power-cycle them if they stop
   responding or stay in transfer mode.
3. **The phone may fail to join the glasses over Wi-Fi Direct.** Likelihood is medium when the
   phone and Android version put the glasses in charge of the Wi-Fi Direct group. That setup has
   yet to be observed live with the glasses. If the phone and glasses disagree about which
   address to use or the 12-second address check times out, the app stops before requesting
   any files and attempts cleanup. File requests stay on the Wi-Fi Direct link. Keep the devices
   nearby and use BLE thumbnails if the join fails.
4. **A slow connection or a missing exit reply can spend the one-use permit.** Likelihood is
   medium on slower phones or Wi-Fi Direct joins. The current time limits and the delay before
   reset have only been tested offline. The app stops before downloading if the count is older
   than 15 seconds and withholds the Wi-Fi Direct reset if the exit reply misses its five-second
   deadline. The import permit has already been used at that point. Keep the devices nearby
   during the import and power-cycle the glasses if they remain in transfer mode.
5. **The glasses or phone can stay in the transfer connection.** Likelihood is low to medium with
   unreliable Bluetooth or Wi-Fi. A Bluetooth drop, a write timeout or a missing exit reply can
   leave the glasses in transfer mode. A Wi-Fi Direct group hosted by the phone can remain active
   after cleanup. The phone's regular Wi-Fi connection is separate. Power-cycle the glasses to
   recover. If the temporary group persists after the glasses disconnect, toggle Wi-Fi on the phone.
6. **Disconnecting Bluetooth during the album safety test can interrupt cleanup.** Likelihood is
   low and depends on deliberately disconnecting during the short test. The app stops without
   further unsafe writes. Leave Bluetooth connected until the test finishes. Power-cycle the
   glasses if you disconnect during the test.
7. **A peer on the Wi-Fi Direct link could read or tamper with the transfer.** Likelihood is low
   because the app confines requests to the agreed peer on that link. The glasses serve files
   over HTTP without encryption or authentication. The app skips DNS lookups, checks filenames,
   caps downloads at 100 MiB (about 105 MB), and verifies the JPEG before saving. Use the feature
   away from untrusted nearby devices if local interception or tampering is a concern.

## Reporting and proposing changes

Send device-safety reports through [private vulnerability reporting](SECURITY.md).

Provide captured-traffic evidence from a consented session that shows the command, response,
expected state change and notification boundaries. Redact identifiers and remove personal media.
Describe the write's side effects, prerequisites, timeouts and recovery, and include offline replay
coverage. Obtain a separate safety review before adding the command to the allow-list or running
it on someone else's glasses.

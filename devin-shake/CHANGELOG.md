# Changelog

## 0.1.0
- Proof of concept. Optional module that starts a QA session recording in the Devin App when the user shakes the device.
- Listens to the accelerometer only in the main process and only while an Activity of the host app is resumed.
- Asks the Devin App for a session through its session provider, then opens the Devin consent screen once. The Devin App owns the consent prompt, the recording and the report.
- Checks the Devin App before a request is sent: the package is installed, its session provider (`com.khosravi.devin.present.session`) is enabled and owned by that package, and its consent screen (`SessionRequestActivity`) is exported, enabled and not protected by a permission. No signing certificate check is performed, so debug and release Devin builds work without shared signing keys.

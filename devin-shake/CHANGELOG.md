# Changelog

## 0.1.0
- Proof of concept. Optional module that starts a QA session recording in the Devin App when the user shakes the device.
- Listens to the accelerometer only in the main process and only while an Activity of the host app is resumed.
- Asks the Devin App for a session through its session provider, then opens the Devin consent screen once. The Devin App owns the consent prompt, the recording and the report.
- Verifies the Devin App by package name and signing certificate before a request is sent. The list of trusted certificates is given at initialization.

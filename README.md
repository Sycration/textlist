# Textlist

An SMS and MMS app for Android built around a scrollable, alphabetical list of contacts instead of a list of conversations.

- Slide along the alphabet at the edge of the screen to reach a contact.
- Messages are deleted once they were read and the conversation is closed, unless they were saved with the button next to them.
- Pictures, videos and files can be viewed and downloaded.
- The text size is set in the app, independently of the device.

Android 10 or later. The app has to be set as the default SMS app. RCS is not available to third-party apps and should be turned off in the previous messaging app first. Saved messages are stored only in the app and are lost when it is uninstalled.

## Building

    ./gradlew assembleDebug

Release builds are signed if `keystore.properties` contains `storeFile`, `password` and `alias`.

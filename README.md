# Oryspath SDK for Android

Sends your app's events and the push token of the signed-in user to Oryspath, and shows the in-app messages your team builds (popup, bottom sheet, banner, full screen), reporting shown, clicked and closed so the journey results count them. Events wait on the phone when there is no network and go later, each one once.

Android 5.0 (API 21) or later. No other libraries: it uses Android's own views, `org.json` and `HttpURLConnection`.

## 1. Turn it on

In Oryspath, Settings -> Connections -> "In-app messages (Oryspath SDK)" -> Turn on. Keep the in-app key (`ory_ih_...`) on your server. Create a browser key (`ory_pk_...`) under Keys for the app.

## 2. Your server signs the user ID

```
user_hash = hex(HMAC-SHA256(key: ORYSPATH_INAPP_KEY, message: user_id))
```

Send `user_hash` to the app with the signed-in user. Never put the in-app key in the app: the browser key and a user ID alone read nothing.

## 3. Add the library

The library is built by JitPack from https://github.com/oryspath/oryspath-android. In `settings.gradle.kts`:

```kotlin
dependencyResolutionManagement {
    repositories { google(); mavenCentral(); maven("https://jitpack.io") }
}
```

In your app module:

```kotlin
implementation("com.github.oryspath:oryspath-android:0.1.1")
```

The library adds the INTERNET permission to your app.

## 4. Use it

```kotlin
// Application.onCreate
Oryspath.shared.configure(this, browserKey = "ory_pk_...", deepLinkScheme = "myapp")

// After sign-in. Traits are profile attributes; never email, phone or tokens (those come from your server).
Oryspath.shared.identify(user.id, user.oryspathHash, mapOf("plan" to "pro"))

// Something the user did. It can start a journey, and fires a "Right after an event" in-app message.
Oryspath.shared.track("cart_viewed", mapOf("items" to 3))
Oryspath.shared.screen("Checkout")

// On sign-out: removes this phone's push token from the user and sends what is waiting.
Oryspath.shared.reset()
```

`Oryspath` and `OryspathInApp` are the same class.

Messages are fetched on `identify` and each time the app comes to the front. They show by their trigger: when the app opens, after some seconds, or right after an event, on the activity in front. Each user sees at most the number per visit set in Settings -> Guardrails -> "In-app per visit". Web-only parts of a trigger (leaving a page, page addresses) are ignored in the app.

## Events

- Events are sent for the signed-in user only. Events from before sign-in wait on the phone (24 hours at most) and go with the user who signs in.
- They go in groups: when 20 are waiting, after 30 seconds, when the app comes to the front or goes to the background, and on sign-in and sign-out. Fewer requests save battery.
- An event that should start a journey right away does not have to wait: call `flush()` after it.

```kotlin
Oryspath.shared.track("checkout_completed", mapOf("value" to 42))
Oryspath.shared.flush()
```

- No network: they stay on the phone (at most 1,000, at most 7 days) and go later. Each event has its own `messageId`, so a retry is stored once.
- Events from the app are like events from a website: they start journeys, but never complete tasks or pay rewards. Send events that move money from your server with a server key.
- `setTracking(false)` stops sending and deletes what is waiting, for your privacy screen.

## Push

Oryspath sends push through your Firebase project (Settings -> Connections -> Push).

```kotlin
// When Firebase gives a token (at start, and in FirebaseMessagingService.onNewToken)
FirebaseMessaging.getInstance().token.addOnSuccessListener { Oryspath.shared.setPushToken(it) }

// When the user opens a notification (the launch intent's extras carry message_id)
Oryspath.shared.pushOpened(intent.extras)
```

The token is saved to the signed-in user (the phone used last), and removed from the user on `reset()`. Opens count on the message in the journey results.

## Buttons

- Web link: opens with ACTION_VIEW.
- App screen: with `deepLinkScheme = "myapp"` the button opens `myapp://<screen>?<params>`; without it, the web fallback if the message has one.
- Copy a code: copies it to the clipboard.
- To handle a button yourself:

```kotlin
Oryspath.shared.onAction = { action, _ ->
    if (action is InAppAction.DeepLink) { router.open(action.screen, action.params); true } else false
}
```

## Campaigns

The same campaign pages as the web SDK (mission, leaderboard, referral, collect and win, mini-games), after `identify`:

```kotlin
Oryspath.shared.campaigns { list -> /* campaigns this user can see */ }
Oryspath.shared.showCampaign(activity, "CMP-1001", "#13294b")          // full screen
container.addView(Oryspath.shared.campaignView(context, "CMP-1001"))   // inside your screen
```

`joinCampaign(id)` and `playCampaign(id, answers)` are there to build your own screen. Each play sends a new random key, so a retry never draws twice. Prizes are drawn and quiz answers checked on the server.

## Your own look

Set `Oryspath.shared.presenter` to your own `InAppPresenter`. Call `done(InAppEvent.CLICKED, action)` or `done(InAppEvent.CLOSED, null)` once. Draw text as plain text, never as HTML.

## Safety

- Images load from https only, links are http(s), tel or an app screen. Anything else in a message is dropped before it is drawn.
- Text is shown as plain text.
- The SDK keeps the user hash in memory only. Waiting events and the push token are kept in the SDK's own private preferences file.

## License

Apache License 2.0. See LICENSE.

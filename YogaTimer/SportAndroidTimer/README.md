# Sport Interval Timer (Android)

Interval sports timer that keeps counting and beeping after the screen turns off until you press **STOP**.

## Sleep / Doze reliability

The previous version used only a coroutine `delay` loop inside a foreground service. Android Doze can suspend those delays when the phone sleeps, so intervals stopped.

This build uses three layers so the timer survives sleep:

1. **Foreground service** (`mediaPlayback`) with an ongoing notification and STOP action
2. **PARTIAL_WAKE_LOCK** (refreshed while running)
3. **AlarmManager `setExactAndAllowWhileIdle`** as a backup wake-up for each tick / beep

On first launch the app asks for:

- Notification permission (Android 13+)
- Battery optimization exemption (strongly recommended)
- Exact alarm permission (Android 12+)

Grant those for best reliability, especially on aggressive OEM battery savers (Xiaomi, Samsung, Huawei, etc.).

## Behavior

- Choose interval (10–120s), optional change-position delay, total session length, and sound
- **START** starts the foreground service; countdown and beeps continue with the screen off
- After the total time ends, a triple beep repeats every interval until **STOP**
- **STOP** (in the app or the notification) fully cancels alarms, wake lock, and the service

## Project layout

```
app/src/main/java/com/sportandroid/timer/
  MainActivity.kt
  IntervalTimerViewModel.kt
  TimerForegroundService.kt
```

Build with Android Studio (AGP + Compose) targeting SDK 35 / minSdk 26.

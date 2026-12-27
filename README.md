# ZeroCode Android (Gradle Project — Ubuntu 24.04 glibc)

Готовый Android Studio / Gradle-проект для сборки APK со встроенным фоновым сервисом, отключением оптимизации батареи, собственным окружением **Ubuntu 24.04 LTS (glibc)** вместо Alpine/Termux и запуском **OpenCode** + исправленного **ZeroCode `server.py`**.

## Почему Ubuntu 24.04 (glibc) вместо Alpine (musl)
В Alpine используется `musl`, из-за чего ломаются стандартные Linux-бинарники OpenCode, Node/Bun и многие Python-пакеты. **Ubuntu 24.04 LTS (`glibc`)** работает с ними из коробки через `apt` и официальный установщик `curl -fsSL https://opencode.ai/install | bash`.

## Что внутри
- `app/src/main/assets/zerocode/` — исправленный `server.py` (перехватывает `BrokenPipeError` и автоматически выбирает `/bin/bash`), `index.html`, `zc-agent`, `build.sh`.
- `ZeroCodeService.kt` — постоянный Foreground Service (`specialUse|dataSync`) с `PARTIAL_WAKE_LOCK` и уведомлением с кнопкой остановки.
- `MainActivity.kt` — `WebView` (`http://127.0.0.1:8787`), встроенный терминал Ubuntu и запрос `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`.
- `LinuxRuntimeManager.kt` — автозагрузка свежего `ubuntu-base-24.04.*-base-<arch>.tar.gz`, установка `python3`, `curl`, `ca-certificates`, `git`, `bash`, `nodejs`, `npm`, установка и запуск `opencode serve --hostname 127.0.0.1 --port 4096` и `python3 /root/zerocode/server.py`.
- `.github/workflows/build-apk.yml` — готовый GitHub Actions workflow для сборки `app-debug.apk`.

## Важно про `proot`
Перед сборкой поместите собранный бинарник `proot` под нужную архитектуру в:
- `app/src/main/jniLibs/arm64-v8a/libproot.so`
- (опционально для эмулятора) `app/src/main/jniLibs/x86_64/libproot.so`

В `app/build.gradle.kts` уже включено `useLegacyPackaging = true`, чтобы `libproot.so` распаковывался с правом выполнения на Android 10+.

## Как собрать APK
- **Android Studio:** откройте `ZeroCodeAndroid` -> синхронизация Gradle -> **Build -> Build APK(s)**.
- **CLI:** `gradle assembleDebug`.
- **GitHub Actions:** загрузите папку в репозиторий — workflow `.github/workflows/build-apk.yml` соберёт `ZeroCode-debug-apk`.

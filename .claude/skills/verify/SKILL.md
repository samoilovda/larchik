---
name: verify
description: Проверка архиватора целиком - ядро на Mac, приложение на эмуляторе или телефоне через adb.
---

1. `tests/core/run.sh` — в конце должно быть `ALL GOOD`.
2. `./gradlew testDebugUnitTest assembleRelease`, перед этим `native/build-core.sh`, если менялось ядро.
3. Эмулятор на английском языке, `export ANDROID_SERIAL=emulator-5554`, `adb install -r`, доступ к файлам: `adb shell appops set icu.samoilov.archiver MANAGE_EXTERNAL_STORAGE allow`.
4. `python3 tests/app.py build/7zz-mac/7zz …` на архивах из `build/compare`, `build/fixtures` и `build/fixtures/rar` (их готовит `python3 tests/make/fixtures.py build/fixtures`). Ожидаемое отличие одно: `link.tar`, где 7-Zip отказывается от файла за ссылкой, а ядро на Rust кладёт его в обычную папку.
5. Руками через `tests/ui.sh`: просмотр фото и текста из архива с паролем (после выхода в `cache/opened` пусто), несколько архивов сразу с разными паролями, архив частями, запуск без доступа ко всем файлам (`appops … deny`), создание 7z с паролем, отмена, большой архив с выключенным экраном, `am start -a VIEW` с `content://`.
6. Файлы: создать `archiver-test/fm` с папками `a` (`1.txt`, `2.txt`, `sub/s.txt`), `b/a` (`1.txt` такой же, `2.txt` другой), `deep`, файлами `n1.txt`…`n6.txt` и `IMG_1.jpg`, затем `sh tests/files.sh`. Прогон одноразовый: файлы он переносит и удаляет. В `b/a` должны остаться и `2.txt`, и `2 (2).txt`.
7. «Сохранить с нормальными именами» на `build/fixtures/real866.zip`: у файлов нового ZIP стоит флаг 0x800. «Проверить архив»: целый, испорченный (один файл назван) и обычный tar (сказано, что сумм нет). PDF: двойное касание приближает, буквы резкие.
8. Язык приложения вернуть: `cmd locale set-app-locales icu.samoilov.archiver --locales ''`. Главный экран с недавними архивами на чужом телефоне не печатать: там личные имена. `adb` не набирает кириллицу, пароли для `app.py` только латиницей.
9. Карта памяти: `adb shell sm set-virtual-disk true`, номер диска покажет `sm list-disks`, затем `sm partition disk:… public`. После проверки `sm set-virtual-disk false`.
10. Удалить за собой `/sdcard/Download/archiver-test`.

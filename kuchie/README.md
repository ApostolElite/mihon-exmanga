# Kuchie с поддержкой автоотметок

[Исходная версия Kuchie 2.6.0](https://github.com/kuchie-app/Kuchie/tree/3001f83da68bcf54a528e61f60a8fe93e069dc28) и [изменения для читалки](read.patch). Изменённые файлы Kuchie распространяются по [MPL 2.0](https://mozilla.org/MPL/2.0/).

После успешной сборки скачайте **Kuchie-ReManga.ipa** в разделе [Releases](https://github.com/ApostolElite/mihon-exmanga/releases). Контрольная сумма находится рядом в файле с расширением .sha256. Архив **Kuchie-ReManga-unsigned** с номером сборки также доступен в [GitHub Actions](https://github.com/ApostolElite/mihon-exmanga/actions/workflows/kuchie.yml) после входа в GitHub. Файл Kuchie-ReManga.ipa нужно подписать перед установкой. Сохраните резервную копию библиотеки. При смене подписи iOS может создать для приложения отдельное хранилище.

## Обновления

GitHub Actions каждые шесть часов проверяет последний стабильный релиз [Kuchie](https://github.com/kuchie-app/Kuchie/releases/latest). Если версия прежняя, проверка заканчивается на Linux. Для новой версии проверяются номер в pubspec.yaml и применимость обоих патчей. Сборка использует точный коммит тега и версию Flutter из .fvmrc. Если патч больше не подходит или тесты не проходят, новая версия не публикуется. Журнал ошибок доступен в Actions.

Начиная со сборки с тегом вида `v2.6.0+1004`, проверка при запуске, фоновая проверка и кнопка в разделе «О приложении» используют [релизы этого репозитория](https://github.com/ApostolElite/mihon-exmanga/releases/latest). После плюса указан номер сборки с патчами. Старую сборку 3 нужно один раз заменить вручную. Уведомление об обновлении открывает страницу релиза. Подпись и установка IPA остаются за пользователем.

Для ручной пересборки выберите **Run workflow**. Основная машина для ручного запуска использует `macos-15`. Для плановых сборок используется `macos-15-intel`. При запуске через push можно выбрать Intel, добавив `[intel]` в сообщение коммита с изменением патча или файла сборки. Обе машины собирают приложение для iPhone ARM64. Запуски выполняются по очереди.

Для сборки на Mac с Xcode, Flutter 3.50.3 и Java 21 выполните из корня репозитория расширения

```sh
git clone https://github.com/kuchie-app/Kuchie.git app
cd app
git checkout v2.6.0
git apply ../kuchie/*.patch
tool/bootstrap
dart tool/check_remanga.dart
ios/MihonRuntime/prepare.sh
bash ../kuchie/build.sh 2.6.0 1004
tool/embed_entitlements
mkdir -p Payload
cp -R build/ios/iphoneos/Runner.app Payload/
zip -qry Kuchie-ReManga.ipa Payload
```

Расширение выдаёт одноразовый идентификатор только для страниц ReManga. Приложение хранит его вместе с конкретным набором страниц до завершения чтения. После сохранения прогресса оно возвращает идентификатор через локальный вызов расширения. Расширение проверяет сеанс и отправляет один ID через POST /api/activity/views/. В памяти остаётся не более 64 ожидающих отметок. Перезапуск среды расширений их сбрасывает.

Для проверки расширения выполните `python3 build.py`, затем `python3 test/kuchie.py` и `python3 test/kuchie_v18.py`. Тесты используют имитацию ответов сайта.

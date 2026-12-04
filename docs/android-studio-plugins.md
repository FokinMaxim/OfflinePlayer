# Плагины Android Studio для этого проекта

Проверено 2026-12-01 через публичный API JetBrains Marketplace (`/api/plugins/{id}`,
`/api/search/compatibleUpdates`) на совместимость с платформой **262**
(Android Studio Rabbit 2 | 2026.2.2). Страницы Marketplace рендерятся JS, поэтому данные брались
из API, а не из HTML.

## Ставить

| Плагин | Зачем | Статус |
| --- | --- | --- |
| [Key Promoter X](https://plugins.jetbrains.com/plugin/9792-key-promoter-x) | Подсказывает горячую клавишу, когда лезешь мышью в меню | v2026.1.2 (05.07.2026), бесплатно |
| [adb_idea](https://plugins.jetbrains.com/plugin/7380-adb-idea) | Uninstall / Kill / Clear Data / Restart одной командой — прямо под проверки «перезапуск в авиарежиме» и «обновление поверх базы v1» | v1.6.20 (02.12.2025), бесплатно |
| [Ktlint](https://plugins.jetbrains.com/plugin/15057-ktlint) | Формат и линт Kotlin в редакторе, читает `.editorconfig` | v0.31.0 (09.11.2026), бесплатно |
| [SonarQube for IDE](https://plugins.jetbrains.com/plugin/7973-sonarqube-for-ide) | Инспекции качества и безопасности поверх встроенных | v13.3 (20.11.2026), бесплатно |
| [kotlin-fill-class](https://plugins.jetbrains.com/plugin/10942-kotlin-fill-class) | Alt+Enter → заполнить все параметры конструктора или `copy()`; с неизменяемыми моделями используется постоянно | v2.2.0 (12.06.2026), бесплатно |
| [JSON To Kotlin Class](https://plugins.jetbrains.com/plugin/9960-json-to-kotlin-class-jsontokotlinclass-) | Вставил ответ сервера курса — получил data class | v3.7.7 (19.04.2025), жив, бесплатно |

## Полезно, по вкусу

| Плагин | Зачем | Статус |
| --- | --- | --- |
| [Grep Console](https://plugins.jetbrains.com/plugin/7125-grep-console) | Раскраска и фильтры Logcat — пригодится для проверок из ДЗ 2 | релиз 06.08.2025, бесплатно |
| [Mermaid](https://plugins.jetbrains.com/plugin/20146-mermaid) | Диаграммы State/Action и слоёв данных прямо в `docs/` | JetBrains, бесплатно |
| [ktfmt](https://plugins.jetbrains.com/plugin/14912-ktfmt) | Жёсткий автоформаттер — альтернатива ktlint, не ставить вместе | v1.3.0 (25.11.2026), бесплатно |
| [Valkyrie — SVG to ImageVector](https://plugins.jetbrains.com/plugin/24786-valkyrie--svg-to-imagevector) | SVG/drawable → `ImageVector` для Compose (замена мёртвому Drawable Importer) | v1.7.1 (23.09.2026), бесплатно |
| [.ignore](https://plugins.jetbrains.com/plugin/7495--ignore) | Шаблоны и подсветка ignore-файлов | JetBrains, бесплатно |
| [CodeGlance Pro](https://plugins.jetbrains.com/plugin/18824-codeglance-pro) | Миникарта кода | бесплатно |
| [GitToolBox](https://plugins.jetbrains.com/plugin/7499-gittoolbox) | Inline-blame, статус ветки, авто-fetch | **freemium**, часть функций после 30 дней платная |
| [Claude Code \[Beta\]](https://plugins.jetbrains.com/plugin/27310-claude-code-beta-) | Официальный плагин Anthropic для JetBrains | на Marketplace висит 0.1.14-beta от 05.12.2025 — CLI свежее |

## Не ставить

- **Android Drawable Importer**, **Android WiFi ADB**, **ADB WIFI** — мертвы с 2016 года,
  несовместимы с текущей платформой.
- **Presentation Assistant** — функция встроена в IDE (`View → Appearance → Presentation Assistant`).
- **Compose Multiplatform for Desktop IDE Support** — помечен JetBrains как deprecated, для
  Android-only проекта не нужен.
- **Room Table Builder**, **RoomEr** — несовместим / 61 загрузка; для ДЗ 8 хватит встроенного
  **Database Inspector** (`View → Tool Windows → App Inspection`).
- **Rainbow Brackets** — freemium (триал 7 дней). Бесплатный
  [Lite-форк](https://plugins.jetbrains.com/plugin/20710-rainbow-brackets-lite--free-and-opensource)
  совместим, но без релизов с апреля 2025.
- **LeakCanary** — это Gradle-зависимость, а не плагин IDE; в проекте уже подключена
  (`debugImplementation(libs.leakcanary)`).
- Уже встроено и отдельного плагина не требует: Database Inspector, Compose Preview, Layout
  Inspector, Android SDK Upgrade Assistant, пэйринг устройства по Wi-Fi, базовая поддержка
  `.gitignore`, Markdown.

## Линтеры: IDE или Gradle

Источник правды — Gradle: `ktlint`/`detekt` подключаются через каталог версий, тогда правила
лежат в репозитории, воспроизводятся на другой машине и показываются одной командой
`./gradlew detekt`. Плагин IDE ставится сверху ради мгновенной обратной связи и форматирования при
сохранении — и обязательно той же версии, иначе будет классическое «локально зелено, в сборке
красно». Плагин **detekt** для IDE — на свой риск: совместим, но релизов нет с марта 2025.

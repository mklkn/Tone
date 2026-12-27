# Участие в разработке / Contributing

**🇷🇺 [Русский](#русский) &nbsp;|&nbsp; EN [English](#english)**

---

<a id="русский"></a>

## 🇷🇺 Русский

### Соглашение о передаче прав на вклад (CLA)

Отправляя pull request, вы подтверждаете, что вправе передать этот код, и даёте автору проекта (mklkn) бессрочное, безотзывное, бесплатное право во всех странах использовать, изменять, сублицензировать и перелицензировать ваш вклад на любых условиях, включая коммерческие. Вместе с проектом вклад распространяется под MIT + Commons Clause.

### Рекомендации по Pull Request

- Держите изменения сфокусированными на одной задаче и избегайте лишнего рефакторинга несвязанного кода.
- Перед отправкой прогоните соответствующие тесты (`gradle testDebugUnitTest` внутри `client-app/` и `android-app/`, `node cf-relay/test_worker.mjs`, `python vps-relay/test_relay.py`).
- Не включайте в PR приватные ключи, токены, файлы `keystore.properties` или артефакты сборки.

---

<a id="english"></a>

## EN English

### Contributor License Agreement (CLA)

By submitting a pull request you confirm that you have the right to submit this code, and you grant the project author (mklkn) a perpetual, irrevocable, worldwide, royalty-free right to use, modify, sublicense and relicense your contribution under any terms, including commercial ones. It is distributed with the project under MIT + Commons Clause.

### Pull Request Guidelines

- Keep pull requests focused on a single change and avoid unrelated refactoring.
- Run the relevant test suites before opening a PR (`gradle testDebugUnitTest` inside `client-app/` and `android-app/`, `node cf-relay/test_worker.mjs`, `python vps-relay/test_relay.py`).
- Do not commit private keys, tokens, `keystore.properties`, or build artifacts.

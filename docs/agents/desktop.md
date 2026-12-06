# Правила Desktop

Указатель: [AGENTS.md](../../AGENTS.md).

## Desktop integration gates
- Desktop-код и CI вести в `PC` и дочерних ветках; не менять `main`, `dev`, Android production code или `pc/linux-user-test`.
- Перед каждым push запускать компиляцию, форматирование и затронутые тесты; зафиксировать source SHA и checked tree SHA и не менять проверяемый блок до завершения его CI.
- Child-branch pull requests к PC получают обязательные Desktop route/network, native runtime, package/install, Kotlin test/lint и coverage jobs; не запускать те же проверки повторно на push дочерней ветки.
- Итоговый gate Kotlin-покрытия — не менее 95% строк и ветвлений; не ослаблять assertions, обязательные проверки и область покрытия.

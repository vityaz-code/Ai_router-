# Отдел coding

- `dispatcher_prompt.md` - системный промпт; router-coding подставляет его первым сообщением. После правки: `docker compose restart router-coding`.
- `diaries/_template.md` - шаблон .md-дневника.

Эта папка смонтирована в router-coding только для чтения (`/department`). Рабочие данные живут в volume `coding_data` (`/data`), других отделов в нём нет. Автоматическая запись дневников пока не реализована.

Учёт квоты и cooldown аккаунтов лежит отдельно, в `coding_state` (`/state`): только числа, без текстов запросов.

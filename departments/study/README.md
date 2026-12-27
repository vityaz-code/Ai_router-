# Отдел study

- `dispatcher_prompt.md` - системный промпт; router-study подставляет его первым сообщением. После правки: `docker compose restart router-study`.
- `diaries/_template.md` - шаблон .md-дневника.

Эта папка смонтирована в router-study только для чтения (`/department`). Рабочие данные живут в volume `study_data` (`/data`), других отделов в нём нет. Автоматическая запись дневников пока не реализована.

Учёт квоты и cooldown аккаунтов лежит отдельно, в `study_state` (`/state`): только числа, без текстов запросов.

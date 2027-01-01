Read [DEVELOPER.md](DEVELOPER.md) and use [android-cli](.agents/skills/android-cli/SKILL.md) for device work.
Run `make check` for code changes.
Keep input and uploads bound to their original pane. Never replay after disconnect.
Ask before installing, changing phone data or publishing. Use synthetic screenshots.

Keep the main Settings screen focused on common tasks and essential setup.
Put new customization options in Advanced by default. Group them with related
controls and choose defaults that work without opening Advanced.

Keep unit tests fast and deterministic. Avoid race-prone or flaky tests; remove
flaky tests rather than keeping them. Focus on meaningful, realistic behaviour
instead of unusual corner cases in isolation.

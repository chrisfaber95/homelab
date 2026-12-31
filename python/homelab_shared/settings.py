"""Settings in config/*.conf: KEY="value" lines, which the shell scripts read as well."""


def read_settings(*files, env):
    """A later file wins, and an environment variable replaces a setting that is in one of the files. A file that isn't
    there counts as empty."""
    settings = {}
    for path in files:
        for line in path.read_text().splitlines() if path.exists() else []:
            line = line.strip()
            if line and not line.startswith("#") and "=" in line:
                key, value = line.split("=", 1)
                settings[key.strip()] = value.strip().strip('"')
    return {key: env.get(key, value) for key, value in settings.items()}

import hashlib


def file_hash(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def tree_hash(root, paths):
    """Of files and whole folders in `root`, names included. A missing file counts too."""
    total = hashlib.sha256()
    for path in paths:
        files = sorted(file for file in path.rglob("*") if file.is_file()) if path.is_dir() else [path]
        for file in files:
            if "__pycache__" in file.parts:
                continue
            total.update(str(file.relative_to(root)).encode() + b"\0")
            total.update(file.read_bytes() if file.is_file() else b"(missing)")
            total.update(b"\0")
    return total.hexdigest()

#!/usr/bin/env python3
"""Локальная проверка текстов. Только для редактора с доступом к файлу БД."""
import argparse
import sys
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
from zdes import db  # noqa: E402


def review(c, person_id, status, editor):
    if status not in ('verified', 'needs_review') or not editor.strip():
        raise ValueError('Нужны статус и имя редактора')
    with c:
        changed = c.execute(
            'UPDATE person SET description_status=?, verified_at=?, verified_by=? '
            "WHERE id=? AND id IN (SELECT person_id FROM story WHERE model!='demo')",
            (status, datetime.now(timezone.utc).isoformat() if status == 'verified' else None,
             editor if status == 'verified' else None, person_id))
        if not changed.rowcount:
            raise ValueError('Нет созданной ИИ карточки с таким ID')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--db', required=True, type=Path)
    parser.add_argument('--person', type=int)
    parser.add_argument('--status', choices=['verified', 'needs_review'])
    parser.add_argument('--editor')
    args = parser.parse_args()
    if not args.db.is_file():
        parser.error('Укажите существующую базу')
    with closing(db.connect(args.db)) as c:
        if args.status:
            if not args.person or not args.editor:
                parser.error('Нужны --person и --editor')
            review(c, args.person, args.status, args.editor)
        for row in c.execute(
            'SELECT p.id, p.full_name, p.description_status, t.fact, p.short_description, s.url '
            'FROM story t JOIN person p ON p.id=t.person_id JOIN source s ON s.id=t.source_id '
            "WHERE t.model!='demo' AND (? IS NULL OR p.id=?)", (args.person, args.person)
        ):
            print(*row, sep='\n', end='\n\n')

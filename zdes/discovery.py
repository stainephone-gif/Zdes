"""Материализация общей карточки. Все операции записи — короткие транзакции."""
from __future__ import annotations

import time
import uuid
from datetime import datetime, timezone

from . import db, importer, research

SAME_SITE_M = 35
LEASE_SECONDS = 90


class Busy(Exception):
    """Другой процесс уже создаёт эту карточку."""


def _by_name(c, name):
    key = research.name_key(name)
    return [p for p in c.execute('SELECT * FROM person')
            if research.name_key(p['full_name']) == key]


def _attach(c, person_id, lat, lon, relation, period=None):
    # Здесь уже взята блокировка записи. Даже при одновременных снимках
    # с небольшим сдвигом GPS ближайшая запись будет видна второму запросу.
    for _, row in db.plaques_near(c, lat, lon, SAME_SITE_M, only_published=False):
        if c.execute('SELECT 1 FROM plaque_subject WHERE plaque_id=? AND person_id=?',
                     (row['id'], person_id)).fetchone():
            return (row['id'], person_id, 'existing') if row['status'] == 'published' else None

    # Точка съёмки приблизительна. Не публикуем необработанный OCR и не
    # приписываем человеку почтовый адрес без подтверждения редактором.
    lat, lon = round(lat, 4), round(lon, 4)
    place_id = c.execute('INSERT INTO place (lat, lon) VALUES (?, ?)', (lat, lon)).lastrowid
    plaque_id = c.execute(
        "INSERT INTO plaque (osm_id, place_id, person_id, lat, lon, relation_type, relation_years, "
        "resolution, status) VALUES (?, ?, ?, ?, ?, ?, ?, 'scan', 'published')",
        (f'scan/{uuid.uuid4().hex}', place_id, person_id, lat, lon, relation, period)).lastrowid
    return plaque_id, person_id, 'new_place'


def _existing(c, p, lat, lon, relation, period=None):
    # Никогда не выводим из архива и не публикуем редакторские черновики.
    if not c.execute("SELECT 1 FROM plaque_subject s JOIN plaque b ON b.id=s.plaque_id "
                     "WHERE s.person_id=? AND b.status='published'", (p['id'],)).fetchone():
        return None
    if p['description_status'] == 'needs_review':
        return None
    return _attach(c, p['id'], lat, lon, relation, period)


def _publish(c, ref, story, lat, lon, relation, period=None):
    person = ref.person
    now = datetime.now(timezone.utc).isoformat()
    person_id = db.upsert(c, 'person', 'wikidata_id', {
        **importer.person_row(person), 'short_description': story.bio, 'description_status': 'drafted',
    })
    source_id = c.execute(
        "INSERT INTO source (entity_type, entity_id, url, title, license, retrieved_at) "
        "VALUES ('person', ?, ?, ?, 'CC BY-SA', ?)",
        (person_id, person.article_url, f'Википедия · версия {ref.revision}', now)).lastrowid
    c.execute("INSERT INTO source (entity_type, entity_id, url, title, license, retrieved_at) "
              "VALUES ('person', ?, ?, 'Wikidata', 'CC0', ?)",
              (person_id, f'https://www.wikidata.org/wiki/{person.wikidata_id}', now))
    c.execute('INSERT INTO story (person_id, fact, source_id, model, created_at) VALUES (?,?,?,?,?)',
              (person_id, story.fact, source_id, story.model, now))
    c.execute('INSERT INTO story_context (person_id, source_id, extract) VALUES (?,?,?)',
              (person_id, source_id, ref.extract[:4000]))
    for link in importer.content_links_for(person):
        c.execute('INSERT INTO content_link (person_id, type, title, url, provider) '
                  'VALUES (:person_id, :type, :title, :url, :provider)', dict(link, person_id=person_id))
    plaque_id, _, _ = _attach(c, person_id, lat, lon, relation, period)
    return plaque_id, person_id, 'new_story'


def discover(c, name, lat, lon, relation, period=None):
    """Известное имя — без сети. Новое — поиск и один автор текста на QID."""
    with c:
        c.execute('BEGIN IMMEDIATE')
        people = _by_name(c, name)
        if people:
            return _existing(c, people[0], lat, lon, relation, period) if len(people) == 1 else None

    ref = research.lookup(name)
    if not ref:
        return None
    qid = ref.person.wikidata_id
    owner = uuid.uuid4().hex
    deadline = time.monotonic() + 3
    while True:
        with c:
            c.execute('BEGIN IMMEDIATE')
            existing = c.execute('SELECT * FROM person WHERE wikidata_id=?', (qid,)).fetchone()
            if existing:
                if research.name_key(existing['full_name']) != research.name_key(name):
                    return None
                return _existing(c, existing, lat, lon, relation, period)
            now = int(time.time())
            c.execute('DELETE FROM generation_claim WHERE expires_at<=?', (now,))
            claimed = c.execute('INSERT OR IGNORE INTO generation_claim VALUES (?,?,?)',
                                (qid, owner, now + LEASE_SECONDS)).rowcount
        if claimed:
            break
        if time.monotonic() >= deadline:
            raise Busy
        time.sleep(0.1)

    try:
        story = research.generate(ref)
        with c:
            c.execute('BEGIN IMMEDIATE')
            if not c.execute('SELECT 1 FROM generation_claim WHERE qid=? AND owner=?',
                             (qid, owner)).fetchone():
                raise Busy
            # Импорт/редактор мог успеть записать карточку во время сетевого вызова.
            existing = c.execute('SELECT * FROM person WHERE wikidata_id=?', (qid,)).fetchone()
            if existing:
                return _existing(c, existing, lat, lon, relation, period)
            return _publish(c, ref, story, lat, lon, relation, period)
    finally:
        with c:
            c.execute('DELETE FROM generation_claim WHERE qid=? AND owner=?', (qid, owner))

# -*- coding: utf-8 -*-
"""HTTP-API приложения. Контракт — docs/07-ADR-002-shared-cards.md."""
from __future__ import annotations

import logging
import os
import tempfile
import time
from contextlib import closing
from datetime import datetime, timezone
from pathlib import Path

import httpx
from fastapi import FastAPI, Form, HTTPException, UploadFile, File
from fastapi.responses import JSONResponse

from . import db, discovery, questions, research
from .matcher import (THRESHOLD_AMBIGUOUS, THRESHOLD_AUTO, Candidate,
                      MIN_MARGIN, parse_inscription, rank)

DB_PATH = os.getenv('ZDES_DB', str(db.DEFAULT_DB))
OCR_ENGINE = os.getenv('ZDES_OCR', 'gigachat')
# Отладочный вход: позволяет прислать текст надписи вместо фотографии.
# Нужен, чтобы проверять сопоставление и клиент без камеры. В проде выключен.
ALLOW_TEXT_INPUT = os.getenv('ZDES_DEBUG_TEXT') == '1'

# Пороги и радиусы живут здесь, а не в приложении: их надо уметь менять
# после первых дней полевых данных, не выпуская новую версию (§6.4 ТЗ).
CONFIG = {
    'radius_m': float(os.getenv('ZDES_RADIUS_M', 75)),
    'radius_fallback_m': float(os.getenv('ZDES_RADIUS_FALLBACK_M', 150)),
    'min_candidates': 3,
    'nearby_radius_m': 500,
    'threshold_auto': THRESHOLD_AUTO,
    'threshold_ambiguous': THRESHOLD_AMBIGUOUS,
    'min_margin': MIN_MARGIN,
    'coverage_note': 'Не удалось уверенно определить человека. Снимите всю надпись крупнее.',
}

DISCOVERY = os.getenv('ZDES_DISCOVERY') == '1'
app = FastAPI(title='Zdes API', version='0.3')
log = logging.getLogger(__name__)


def conn():
    return db.connect(DB_PATH)


def _now():
    return datetime.now(timezone.utc).isoformat()


def _plaque_brief(row, distance_m=None, person=None):
    out = {
        'plaque_id': row['id'],
        'inscription': row['inscription'],
        'place_id': row['place_id'],
        'provisional': row['resolution'] == 'scan',
        'lat': row['lat'], 'lon': row['lon'],
        'relation_type': row['relation_type'],
        'relation_years': row['relation_years'],
    }
    if distance_m is not None:
        out['distance_m'] = round(distance_m)
    if person:
        out['person'] = {
            'id': person['id'], 'full_name': person['full_name'],
            'years': _years_label(person),
            'occupation': person['occupation'],
        }
    return out


def _years_label(person):
    b, d = person['birth_year'], person['death_year']
    return f'{b or "?"}–{d or "?"}' if (b or d) else None


def _person_row(c, person_id):
    return c.execute('SELECT * FROM person WHERE id = ?', (person_id,)).fetchone()


# --------------------------------------------------------------------------

@app.get('/v1/config')
def get_config():
    return {**CONFIG, 'discovery': DISCOVERY, 'ocr_engine': OCR_ENGINE,
            'questions': bool(os.getenv('GIGACHAT_CREDENTIALS'))}


@app.get('/health')
def health():
    with closing(conn()) as c:
        published = c.execute("SELECT COUNT(*) FROM plaque WHERE status='published'").fetchone()[0]
        total = c.execute('SELECT COUNT(*) FROM plaque').fetchone()[0]
    return {'ok': True, 'plaques_published': published, 'plaques_total': total,
            'ocr_engine': OCR_ENGINE}


@app.get('/v1/nearby')
def nearby(lat: float, lon: float, radius: float = 500, limit: int = 100):
    radius = min(radius, 2000)
    limit = max(0, min(limit, 100))
    with closing(conn()) as c:
        found = db.plaques_near(c, lat, lon, radius)[:limit]
        items = []
        for distance, row in found:
            for person in c.execute(
                    'SELECT p.* FROM person p JOIN plaque_subject s ON p.id=s.person_id '
                    'WHERE s.plaque_id=?', (row['id'],)):
                items.append(_plaque_brief(row, distance, person))
    return {'items': items[:limit], 'radius_m': radius,
            'coverage_note': 'В этом радиусе пока нет известных досок.'}


@app.get('/v1/person/{person_id}')
def person_card(person_id: int, lat: float | None = None, lon: float | None = None,
                plaque_id: int | None = None):
    with closing(conn()) as c:
        person = _person_row(c, person_id)
        plaques = [_plaque_brief(r) for r in c.execute(
            "SELECT b.* FROM plaque b JOIN plaque_subject s ON s.plaque_id=b.id "
            "WHERE s.person_id=? AND b.status='published' ORDER BY b.id", (person_id,))]
        if not person or not plaques:
            raise HTTPException(404, 'персона не найдена')

        if plaque_id is not None:
            if not any(b['plaque_id'] == plaque_id for b in plaques):
                raise HTTPException(404, 'доска не связана с этой персоной')
            plaques.sort(key=lambda b: b['plaque_id'] != plaque_id)
        elif lat is not None and lon is not None:
            plaques.sort(key=lambda b: db.haversine_m(lat, lon, b['lat'], b['lon']))
        for plaque in plaques:
            place = c.execute('SELECT address FROM place WHERE id=?', (plaque['place_id'],)).fetchone()
            plaque['address'] = place['address'] if place else None
        story = c.execute('SELECT fact FROM story WHERE person_id=?', (person_id,)).fetchone()
        review = person['description_status'] == 'needs_review'
        works = []
        for w in c.execute("SELECT * FROM work WHERE person_id = ? AND status = 'published'",
                           (person_id,)):
            item = {'id': w['id'], 'title': w['title'], 'work_type': w['work_type'],
                    'authorship': w['authorship'], 'lat': w['lat'], 'lon': w['lon'],
                    'built_year': w['built_year']}
            if lat is not None and lon is not None and w['lat']:
                item['distance_m'] = round(db.haversine_m(lat, lon, w['lat'], w['lon']))
            works.append(item)
        # Ближайшее — первым: смысл блока в том, чтобы дойти, а не прочитать
        works.sort(key=lambda w: w.get('distance_m', 10 ** 9))

        links = [dict(r) for r in c.execute(
            'SELECT id, type, title, url, provider FROM content_link '
            'WHERE person_id = ? AND is_alive = 1', (person_id,))]

        relations = []
        for r in c.execute(
                "SELECT * FROM relation WHERE status='published' AND trim(caption)!='' AND "
                "((from_type='person' AND from_id=?) OR (from_type='plaque' AND from_id=?))",
                (person_id, plaques[0]['plaque_id'])):
            target_type, target_id = r['to_type'], r['to_id']
            if target_type == 'plaque':
                target = c.execute("SELECT person_id FROM plaque WHERE id=? AND status='published'",
                                   (target_id,)).fetchone()
                if not target or not target['person_id']:
                    continue
                target_type, target_id = 'person', target['person_id']
            if target_type == 'person' and not c.execute(
                    "SELECT 1 FROM plaque_subject s JOIN plaque b ON b.id=s.plaque_id "
                    "WHERE s.person_id=? AND b.status='published'", (target_id,)).fetchone():
                continue
            relations.append({'kind': r['relation_kind'], 'caption': r['caption'],
                              'to_type': target_type, 'to_id': target_id,
                              'plaque_id': r['to_id'] if r['to_type'] == 'plaque' else None,
                              'confidence': r['confidence']})

        for other in plaques[1:]:
            if not any(r['plaque_id'] == other['plaque_id'] for r in relations):
                relations.append({'kind': 'other_address', 'caption': other['address'] or 'Другая доска',
                                  'to_type': 'person', 'to_id': person_id,
                                  'plaque_id': other['plaque_id'], 'confidence': 'computed'})

        sources = [dict(r) for r in c.execute(
            "SELECT url, title, license FROM source WHERE "
            "(entity_type='person' AND entity_id=?) OR (entity_type='plaque' AND entity_id=?)",
            (person_id, plaques[0]['plaque_id']))]
        if person['article_url'] and not any(s['url'] == person['article_url'] for s in sources):
            sources.append({'url': person['article_url'], 'title': 'Википедия',
                            'license': 'CC BY-SA'})

    return {
        'id': person['id'],
        'can_ask': bool(os.getenv('GIGACHAT_CREDENTIALS')) and not review
                   and (story is not None or person['description_status'] == 'verified'),
        'full_name': person['full_name'],
        'years': _years_label(person),
        'occupation': person['occupation'],
        'fact': story['fact'] if story and not review else None,
        'short_description': None if review else person['short_description'],
        'card_status': ('needs_review' if review else
                        'verified' if person['description_status'] == 'verified' else
                        'demo' if person['description_status'] == 'demo' else
                        'ai_generated' if story else 'unverified'),
        'description_status': person['description_status'],
        'portrait_url': person['portrait_url'],
        'plaques': plaques,
        'works': works,
        'content_links': links,
        'relations': relations,
        'sources': sources,
    }


@app.get('/v1/search')
def search(q: str, limit: int = 20):
    if len(q.strip()) < 3:
        return {'items': []}
    with closing(conn()) as c:
        rows = c.execute(
            'SELECT id, full_name, birth_year, death_year, occupation FROM person '
            "WHERE (full_name LIKE ? OR surname LIKE ?) AND EXISTS "
            "(SELECT 1 FROM plaque_subject s JOIN plaque b ON s.plaque_id=b.id "
            "WHERE s.person_id=person.id AND b.status='published') LIMIT ?",
            (f'%{q}%', f'%{q}%', limit)).fetchall()
    return {'items': [dict(r) for r in rows]}


@app.post('/v1/recognize')
def recognize(
    image: UploadFile | None = File(None),
    text: str | None = Form(None),
    lat: float | None = Form(None, ge=-90, le=90),
    lon: float | None = Form(None, ge=-180, le=180),
    accuracy: float | None = Form(None, gt=0, allow_inf_nan=False),
    contribute: bool = Form(False),
):
    started = time.monotonic()
    hint, single = None, True

    if text is not None and ALLOW_TEXT_INPUT:
        ocr_text, engine_name = text, 'debug-text'
    elif image is not None:
        from .ocr import ENGINES

        engine = ENGINES.get(OCR_ENGINE)
        if engine is None:
            raise HTTPException(503, f'движок {OCR_ENGINE} не настроен')
        reason = engine.available()
        if reason:
            raise HTTPException(503, f'движок {OCR_ENGINE} недоступен: {reason}')

        payload = image.file.read(8 * 1024 * 1024 + 1)
        if len(payload) > 8 * 1024 * 1024:
            raise HTTPException(413, 'изображение слишком большое')

        suffix = Path(image.filename or '').suffix.lower()
        if suffix not in {'.webp', '.png', '.jpeg', '.jpg'}:
            suffix = '.jpg'
        # В Windows нельзя повторно открыть NamedTemporaryFile с удалением при закрытии.
        # Передаём движку закрытый файл со служебным именем в отдельной папке.
        with tempfile.TemporaryDirectory(prefix='zdes-') as directory:
            path = Path(directory) / ('plaque' + suffix)
            path.write_bytes(payload)
            result = engine.read(str(path))
        if result.error:
            raise HTTPException(503, 'распознавание не удалось')
        ocr_text = result.structured.get('full_text', result.text)
        if result.structured.get('legible') is False:
            ocr_text = ''
        if OCR_ENGINE == 'gigachat' and 'single_subject' in result.structured:
            single = result.structured['single_subject']
            hint = result.structured.get('name', '')
        engine_name = OCR_ENGINE
    else:
        raise HTTPException(400, 'нужна фотография')

    if len(ocr_text) > 3000:
        raise HTTPException(400, 'слишком длинная надпись')

    with closing(conn()) as c:
        # Гео-фильтр — основной источник точности. Без координат работаем
        # по всей базе: по модели это стоит около 3 п.п. точности.
        if lat is not None and lon is not None:
            radius = CONFIG['radius_m']
            found = db.plaques_near(c, lat, lon, radius)
            if len(found) < CONFIG['min_candidates']:
                radius = CONFIG['radius_fallback_m']
                found = db.plaques_near(c, lat, lon, radius)
        else:
            # Координат нет — работаем по всей базе. Расстояние ставим
            # нейтральное: нулевое означало бы «стоим вплотную ко всем сразу»
            # и завышало бы уверенность там, где мы как раз не уверены.
            radius = CONFIG['radius_fallback_m']
            neutral = radius / 2
            found = [(neutral, r) for r in c.execute(
                "SELECT * FROM plaque WHERE status='published'")]

        precise = (lat is not None and lon is not None and accuracy is not None
                   and accuracy <= 30)
        name = research.plaque_name(ocr_text, hint) if single else None
        parsed = parse_inscription(ocr_text)
        relation = parsed.relation
        can_add = DISCOVERY and contribute and precise and name and relation
        candidates, by_id = [], {}
        for distance, row in found:
            for person in c.execute(
                    'SELECT p.* FROM person p JOIN plaque_subject s ON p.id=s.person_id '
                    'WHERE s.plaque_id=?', (row['id'],)):
                if name and len(research.name_key(person['full_name'])) == 3:
                    if research.name_key(name) != research.name_key(person['full_name']):
                        continue
                    if can_add and distance > discovery.SAME_SITE_M:
                        continue
                key = f"{row['id']}/{person['id']}"
                candidates.append(Candidate(
                    plaque_id=key, surname=person['surname'] or person['full_name'],
                    birth_year=person['birth_year'], death_year=person['death_year'],
                    distance_m=distance,
                    exact_name=bool(name and research.name_key(name) == research.name_key(person['full_name'])),
                ))
                by_id[key] = (row, person, distance)

        status, scored = rank(ocr_text, candidates, radius_m=radius)
        if status == 'matched' and not single:
            status = 'ambiguous'
        items = []
        for score, cand in scored[:3]:
            row, person, distance = by_id[cand.plaque_id]
            item = _plaque_brief(row, distance if lat is not None and lon is not None else None, person)
            item['score'] = round(score, 3)
            items.append(item)

        outcome = 'existing' if status == 'matched' else None
        note = CONFIG['coverage_note']
        if status == 'not_found' and can_add:
            try:
                result = discovery.discover(c, name, lat, lon, relation, parsed.period_label)
                if not result:
                    note = 'Не удалось однозначно подтвердить имя и место. Доска не добавлена.'
                if result:
                    plaque_id, person_id, outcome = result
                    row = c.execute('SELECT * FROM plaque WHERE id=?', (plaque_id,)).fetchone()
                    distance = db.haversine_m(lat, lon, row['lat'], row['lon'])
                    items = [_plaque_brief(row, distance, _person_row(c, person_id))]
                    status = 'matched'
            except discovery.Busy:
                note = 'Карточка уже создаётся. Попробуйте ещё раз через несколько секунд.'
            except (httpx.HTTPError, ValueError, TypeError, KeyError, AttributeError, OSError) as error:
                log.warning('Discovery failed: %s', type(error).__name__)
                note = 'Не удалось проверить источники или подготовить текст. Попробуйте позже.'
        elif status == 'not_found' and contribute and not DISCOVERY:
            note = 'Пополнение базы на этом сервере выключено. Можно искать известные доски.'
        elif status == 'not_found' and DISCOVERY and not contribute and name and relation:
            note = 'Доски нет в каталоге. Нажмите «Снять ещё раз», затем «Добавить доску».'
        elif status == 'not_found' and DISCOVERY and contribute and not precise:
            note = 'Для добавления новой доски нужна свежая геопозиция с точностью до 30 м.'

        # В журнале нет текста, фото, координат, списка мест и идентификатора телефона.
        c.execute('INSERT INTO recognition_event (created_at, engine, top_score, outcome) '
                  'VALUES (?,?,?,?)',
                  (_now(), engine_name, items[0].get('score') if items else None, outcome or status))
        c.commit()

    return JSONResponse({
        'status': status,
        'discovery': outcome,
        'ocr_text': ocr_text,
        'engine': engine_name,
        'latency_ms': int((time.monotonic() - started) * 1000),
        'candidates': items,
        # Подсказку о покрытии показываем, когда не смогли опознать —
        # именно там пользователю нужно объяснение, а не пустой экран.
        'coverage_note': note if status == 'not_found' else None,
    })


@app.post('/v1/person/{person_id}/ask')
def ask(person_id: int, request: questions.AskRequest):
    card = person_card(person_id, plaque_id=request.plaque_id)
    if card['card_status'] in ('needs_review', 'unverified'):
        return questions.NO_DATA
    with closing(conn()) as c:
        sources = questions.materials(c, card)
    try:
        return questions.answer(card['full_name'], sources, request)
    except (httpx.HTTPError, ValueError, KeyError, TypeError, AttributeError, OSError) as exc:
        log.warning('Question failed: %s', type(exc).__name__)
        raise HTTPException(503, 'Ответы временно недоступны') from None

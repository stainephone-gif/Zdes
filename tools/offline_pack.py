"""Build a private Android pack from editorial records, a Moscow export or the shared DB."""
import argparse
import base64
import csv
import io
import json
import re
import sqlite3
import struct
import subprocess
import tempfile
from contextlib import closing
from pathlib import Path

from PIL import Image, ImageOps

ROOT = Path(__file__).resolve().parents[1]
VISION = ROOT / 'android/app/src/main/java/app/zdes/data/PlaqueVision.java'
REFERENCE = ROOT / 'tools/ReferenceFeatures.java'
MOS = 'https://data.mos.ru/opendata/2801'


def city_text(props):
    """Keep the inscription distinct from registry notes. Photo contains IDs, not image bytes."""
    parts = []
    text = (props.get('Text') or '').strip()
    if text:
        parts.append('Надпись по данным города\n' + text)
    details = []
    material = props.get('Material')
    if isinstance(material, list):
        material = ', '.join(material)
    if props.get('Details'):
        details.append(props['Details'].strip())
    if material:
        details.append('Материал — ' + material.strip())
    # Some dates only have year precision in the registry.
    date = re.fullmatch(r'(?:\d{2}\.\d{2}\.)?(\d{4})', props.get('InstallationDate') or '')
    if date:
        details.append('Год установки — ' + date[1])
    if props.get('InstallationComment'):
        details.append(props['InstallationComment'].strip())
    authors = props.get('Authors')
    if isinstance(authors, list):
        for author in authors:
            if isinstance(author, dict) and author.get('AuthorsName') and author.get('Profession'):
                details.append(author['Profession'].capitalize() + ' — ' + author['AuthorsName'])
    if details:
        parts.append('О доске\n' + '\n'.join(details))
    if props.get('LocationInfo'):
        parts.append('О месте\n' + props['LocationInfo'].strip())
    return '\n\n'.join(parts)


def city_rows(path):
    with path.open(encoding='utf-8-sig', newline='') as file:
        if path.suffix.lower() == '.csv':
            sample = file.read(4096)
            file.seek(0)
            rows = csv.DictReader(file, delimiter=';' if ';' in sample.splitlines()[0] else ',')
        else:
            data = json.load(file)
            rows = data.get('features', data.get('rows', [])) if isinstance(data, dict) else data
        for row in rows:
            props = row.get('Cells') or row.get('properties') or row
            record = dict(props)
            record['global_id'] = row.get('global_id') or props.get('global_id') or props.get('ID')
            point = None
            for geo in [row.get('geometry'), props.get('geoData'), props.get('geodata_center')]:
                if isinstance(geo, str):
                    try:
                        geo = json.loads(geo)
                    except ValueError:
                        continue
                if not isinstance(geo, dict) or geo.get('type') != 'Point':
                    continue
                try:
                    lon, lat = (float(v) for v in geo['coordinates'][:2])
                except (ValueError, KeyError, TypeError):
                    continue
                # WGS84 в GeoJSON идёт в порядке долгота, широта. Проверяем регион.
                if 54.9 < lat < 56.3 and 36.5 < lon < 38.5:
                    point = lat, lon
                    break
            if not point or not record['global_id'] or not props.get('Name'):
                continue
            yield dict(key='mos/'+str(record['global_id']), name=props['Name'],
                       address=props.get('Location') or 'Москва', text=city_text(props),
                       source=f"Портал открытых данных Москвы · запись {record['global_id']}\n{MOS}",
                       lat=point[0], lon=point[1])


def combine(city, overlay, links):
    """Only an explicit, reviewed key pair may replace a city record. Null keeps an extra."""
    if overlay.get('version') != 1 or not isinstance(overlay.get('items'), list):
        raise ValueError('Нужен каталог версии 1')
    items = overlay['items']
    if not isinstance(links, dict) or set(links) != {r['key'] for r in items} or len(links) != len(items):
        raise ValueError('Для каждой локальной доски укажите ровно одно решение')
    by_key = {r['key']: r for r in city}
    if len(by_key) != len(city) or not city:
        raise ValueError('Проверьте городские идентификаторы и число записей')
    extras, used = [], set()
    for item in items:
        target = links[item['key']]
        if target is None:
            extras.append(item)
            continue
        if not isinstance(target, str) or target not in by_key or target in used:
            raise ValueError('Нет однозначной городской записи для ' + item['key'])
        used.add(target)
        record = by_key[target]
        merged = dict(record, name=item['name'], source=record['source'] + '\n' + item['source'],
                      text='\n\n'.join(filter(None, (item['text'], record['text']))))
        if item.get('features'):
            merged['features'] = item['features']
        by_key[target] = merged
    return list(by_key.values()) + extras


def checked_features(encoded):
    """Match PlaqueVision.valid, including signed big-endian coordinates."""
    if not isinstance(encoded, str) or not 216 <= len(encoded) <= 12800:
        raise ValueError('Проверьте размер эталона')
    raw = base64.b64decode(encoded, validate=True)
    if not 160 <= len(raw) <= 9600 or len(raw) % 20 or any(
            not (0 <= x <= 1000 and 0 <= y <= 1000)
            for x, y in struct.iter_unpack('>hh16x', raw)):
        raise ValueError('Некорректный эталон')
    return encoded


def published(path):
    with closing(sqlite3.connect(path.resolve().as_uri()+'?mode=ro', uri=True)) as conn:
        conn.row_factory = sqlite3.Row
        for row in conn.execute("""
            SELECT b.id AS plaque_id, p.id AS person_id, p.full_name, b.lat, b.lon,
                   b.inscription, l.address, p.short_description, p.article_url, s.fact, b.osm_id
              FROM plaque b JOIN plaque_subject a ON a.plaque_id=b.id
              JOIN person p ON p.id=a.person_id LEFT JOIN place l ON l.id=b.place_id
              LEFT JOIN story s ON s.person_id=p.id
             WHERE b.status='published' AND p.description_status='verified'
                   AND b.resolution!='scan'
                   AND (SELECT count(*) FROM plaque_subject WHERE plaque_id=b.id)=1
             ORDER BY b.id"""):
            source = row['article_url'] or 'Каталог «Здесь»'
            if row['osm_id'].startswith(('node/', 'way/', 'relation/')):
                source += ' · © OpenStreetMap contributors, ODbL · https://www.openstreetmap.org/copyright'
            text = '\n\n'.join(v for v in [row['fact'], row['short_description'], row['inscription']] if v)
            yield dict(key=f"zdes/{row['plaque_id']}/{row['person_id']}", name=row['full_name'],
                       address=row['address'] or 'Адрес уточняется', source=source, text=text,
                       lat=row['lat'], lon=row['lon'])


def image_bytes(path):
    with Image.open(path, formats=('JPEG', 'PNG', 'WEBP')) as raw:
        if raw.width * raw.height > 24000000 or getattr(raw, 'is_animated', False):
            raise ValueError('Нужен одиночный кадр до 24 Мп')
        image = ImageOps.exif_transpose(raw).convert('RGB')
        image.thumbnail((1600, 1600))
        jpeg = io.BytesIO()
        image.save(jpeg, 'JPEG', quality=85)
        gray = Image.open(jpeg).convert('L')
        return struct.pack('>ii', *gray.size) + gray.tobytes()


def describe(files, matrix=False):
    if matrix and len(files) > 16:
        raise ValueError("Одна тестовая матрица рассчитана на 16 фотографий")
    with tempfile.TemporaryDirectory() as temp:
        subprocess.run(['java', '-m', 'jdk.compiler/com.sun.tools.javac.Main',
                        '-encoding', 'UTF-8', '-d', temp, str(VISION), str(REFERENCE)], check=True)
        command = ['java', '-cp', temp, 'ReferenceFeatures'] + (['matrix'] if matrix else [])
        for offset in range(0, len(files), 16):
            batch = files[offset:offset+16]
            payload = struct.pack('>i', len(batch))+b''.join(image_bytes(p) for p in batch)
            yield from subprocess.check_output(command, input=payload).decode('ascii').splitlines()


def build(rows, title, photos=None):
    if not 1 <= len(title) <= 120 or not 1 <= len(rows) <= 3000:
        raise ValueError('Проверьте название и количество записей (от 1 до 3000)')
    ids, references, files, items = set(), [], [], []
    for row in rows:
        item = {k: row[k] for k in ('key', 'name', 'address', 'text', 'source')}
        for key, limit in [('key', 150), ('name', 450), ('address', 500), ('text', 6000), ('source', 1000)]:
            if not isinstance(item[key], str) or len(item[key]) > limit or (not item[key].strip() and key != 'text'):
                raise ValueError('Некорректное поле '+key)
        if item['key'] in ids:
            raise ValueError('Повтор идентификатора '+item['key'])
        ids.add(item['key'])
        if row.get('lat') is not None or row.get('lon') is not None:
            lat, lon = float(row['lat']), float(row['lon'])
            if not (-90 <= lat <= 90 and -180 <= lon <= 180):
                raise ValueError('Некорректные координаты')
            item.update(lat=lat, lon=lon)
        if row.get('features'):
            if row.get('photo'):
                raise ValueError('Укажите только один эталон')
            item['features'] = checked_features(row['features'])
        if row.get('photo'):
            if not photos:
                raise ValueError('Укажите --photos')
            photo = (photos / row['photo']).resolve()
            if not photo.is_relative_to(photos.resolve()) or not photo.is_file():
                raise ValueError('Проверьте папку эталонов')
            files.append(photo)
            references.append(item)
        items.append(item)
    if files:
        for item, feature in zip(references, describe(files), strict=True):
            item['features'] = checked_features(feature)
    payload = json.dumps(dict(version=1, title=title, items=items),
                         ensure_ascii=False, separators=(',', ':')).encode()
    if len(payload) > 12*1024*1024:
        raise ValueError('Разделите каталог по районам, лимит 12 МБ')
    return payload


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--records', type=Path, help='Editorial JSON list, optionally with photo filenames')
    source.add_argument('--city', type=Path, help='Moscow CSV, GeoJSON or JSON')
    source.add_argument('--db', type=Path, help='Existing Zdes database (read-only)')
    parser.add_argument('--photos', type=Path)
    parser.add_argument('--overlay', type=Path, help='Private v1 pack to combine with --city')
    parser.add_argument('--links', type=Path, help='Reviewed mapping from overlay keys to city keys or null')
    parser.add_argument('--title', required=True)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    if (args.overlay or args.links) and not (args.city and args.overlay and args.links):
        parser.error('Укажите --city, --overlay и --links вместе')
    if args.city:
        rows = list(city_rows(args.city))
        if args.overlay:
            rows = combine(rows, json.loads(args.overlay.read_bytes()), json.loads(args.links.read_bytes()))
    elif args.db:
        rows = list(published(args.db))
    else:
        rows = json.loads(args.records.read_text(encoding='utf-8-sig'))
    data = build(rows, args.title, args.photos)
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open('xb') as out:
        out.write(data)
    print(len(rows), 'записей,', sum(bool(r.get('photo') or r.get('features')) for r in rows),
          'эталонов,', len(data), 'байт')

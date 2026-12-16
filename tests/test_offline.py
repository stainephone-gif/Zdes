"""Closed-catalog assembly and on-device feature checks. No external requests."""
import base64
import csv
import json
import random
import shutil
import tempfile
import unittest
from contextlib import closing
from pathlib import Path

from PIL import Image, ImageDraw

from tools import offline_pack as pack
from zdes import db, osm


class OfflineTests(unittest.TestCase):
    def setUp(self):
        self.folder = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.entry = dict(key='a', name='Ученый', address='Дом', source='Фото', text='Текст')

    def test_city_same_house_reversed_and_missing_positions(self):
        p = self.folder / 'city.json'
        def entry(i, coords):
            return dict(global_id=i, Cells=dict(Name='Доска '+str(i), Location='Дом 1', Text='Здесь жил',
                                                 geoData=dict(type='Point', coordinates=coords)))
        p.write_text(json.dumps([entry(12, [37.6, 55.7]), entry(13, [37.6, 55.7]),
                                 entry(14, [55.7, 37.6]), entry(15, [])]))
        data = json.loads(pack.build(list(pack.city_rows(p)), 'Москва'))
        self.assertEqual([r['key'] for r in data['items']], ['mos/12','mos/13'])
        self.assertEqual(data['items'][0]['lat'], 55.7)

    def test_city_csv(self):
        path = self.folder/'export.csv'
        with path.open('w', encoding='utf-8-sig', newline='') as f:
            csv.writer(f, delimiter=';').writerows([['ID', 'Name', 'geodata_center'],
                [15, 'Писатель', '{"type":"Point","coordinates":[37.5,55.75]}']])
        self.assertEqual(next(pack.city_rows(path))['lon'], 37.5)

    def test_moscow_details_attribution_and_no_remote_photos(self):
        path = self.folder / 'city.json'
        row = dict(global_id=3100000001, Name='Памяти мастера', Location='Дом 1',
                   Text='Мастер работал здесь', Photo=[{'Photo': 'private-uuid'}],
                   Material=['мрамор', 'бронза'], InstallationDate='01.07.1990',
                   Authors=[dict(Profession='скульптор', AuthorsName='Автор')],
                   geodata_center=dict(type='Point', coordinates=[37.6, 55.7]))
        path.write_text(json.dumps([row]))
        data = pack.build(list(pack.city_rows(path)), 'Москва')
        item = json.loads(data)['items'][0]
        self.assertNotIn(b'private-uuid', data)
        self.assertNotIn('features', item)
        self.assertIn(pack.MOS, item['source'])
        self.assertIn('3100000001', item['source'])
        for word in ['Мастер работал здесь', 'мрамор, бронза', '1990', 'Автор']:
            self.assertIn(word, item['text'])
        self.assertNotIn('01.07', item['text'])

    def test_approved_overlay_keeps_reference_and_same_person_elsewhere(self):
        key = 'mos/10'
        city = [dict(self.entry, key=key, source=pack.MOS, lat=55.75, lon=37.6),
                dict(self.entry, key='mos/11', address='Другой дом')]
        ref = base64.b64encode(bytes(160)).decode()
        pilot = dict(self.entry, key='a', features=ref, text='Первый факт', address='Нужна сверка')
        overlay = dict(version=1, items=[pilot, dict(self.entry, key='b')])
        rows = pack.combine(city, overlay, {'a': key, 'b': None})
        items = json.loads(pack.build(rows, 'Москва'))['items']
        self.assertEqual([r['key'] for r in items], [key, 'mos/11', 'b'])
        self.assertEqual(items[0]['features'], ref)
        self.assertEqual(items[0]['address'], 'Дом')
        self.assertEqual(items[0]['lat'], 55.75)
        self.assertEqual(items[0]['text'], 'Первый факт\n\nТекст')
        self.assertIn(pack.MOS, items[0]['source'])
        self.assertIn('Фото', items[0]['source'])
        self.assertNotIn('features', items[1])
        for links in [{'a': key}, {'a': key, 'b': key}, {'a': 'missing', 'b': None}]:
            with self.assertRaises(ValueError):
                pack.combine(city, overlay, links)
        with self.assertRaises(ValueError):
            pack.combine(city + [city[0]], overlay, {'a': key, 'b': None})

    def test_invalid_saved_features(self):
        for bad in ['?' * 216, base64.b64encode(bytes(161)).decode(),
                    base64.b64encode(bytes([255]) * 160).decode(), base64.b64encode(bytes(140)).decode()]:
            with self.assertRaises(ValueError):
                pack.build([dict(self.entry, features=bad)], 'Тест')
        with self.assertRaises(ValueError):
            pack.build([dict(self.entry, features=base64.b64encode(bytes(160)).decode(),
                             photo='file.jpg')], 'Тест', self.folder)

    def test_preserve_same_house_without_inscriptions(self):
        def plaque(osm_id, person):
            return osm.OsmPlaque(osm_id, 55.75, 37.6, None, person, None, None, None)
        rows = [plaque('node/1', 'Q1'), plaque('node/2', 'Q2'), plaque('way/1', 'Q1')]
        self.assertEqual(len(osm.deduplicate(rows)), 2)
        self.assertEqual(osm.parse_response({'elements': [{'type':'node','id':3,'lat':55,
            'lon':37, 'tags':{'memorial':'bust','inscription':'Бюст'}}]}), [])

    def test_no_duplicate_id_bad_point_or_external_photo(self):
        for records in ([self.entry]*2, [dict(self.entry, lat=123, lon=40)],
                        [dict(self.entry, photo='../not-allowed.jpg')]):
            with self.assertRaises(ValueError):
                pack.build(records, 'Тест', self.folder)

    def test_export_only_checked_published(self):
        path = self.folder/'db'
        with closing(db.connect(path)) as c:
            c.execute("INSERT INTO person(id,full_name,name_normalized,description_status) "
                      "VALUES (1,'А','А','verified'),(2,'Б','Б','needs_review')")
            for i, (person, status, resolution) in enumerate([(1,'published','manual'),
                (2,'published','manual'),(1,'draft','manual'),(1,'published','scan')],1):
                c.execute('INSERT INTO plaque(osm_id,person_id,status,resolution,lat,lon) '
                          'VALUES (?,?,?,?,55,37)', (f'node/{i}',person,status,resolution))
            c.commit()
        self.assertEqual([v['key'] for v in pack.published(path)], ['zdes/1/1'])

    @unittest.skipUnless(shutil.which('java'), 'JDK required')
    def test_same_visual_pattern_and_reject_other(self):
        paths = []
        for seed in (18, 18, 76):
            generator = random.Random(seed)
            image = Image.new('L', (420,500), 32)
            brush = ImageDraw.Draw(image)
            for _ in range(125):
                x, y = generator.randint(5,375), generator.randint(5,455)
                brush.rectangle((x,y,x+generator.randint(3,40),y+generator.randint(3,40)),
                                fill=generator.randint(65,255))
            if len(paths)==1:
                image = image.crop((25,25,395,475))
            path = self.folder / f'example{len(paths)}.png'
            image.save(path)
            paths.append(path)
        scores = [list(map(int, line.split())) for line in pack.describe(paths, matrix=True)]
        self.assertGreaterEqual(scores[0][1], 8)
        self.assertLess(scores[0][2], 8)
        record = dict(self.entry, photo=paths[0].name)
        raw = pack.build([record], 'Test', self.folder)
        self.assertNotIn(b'example0.png', raw)
        features = base64.b64decode(json.loads(raw)['items'][0]['features'], validate=True)
        self.assertTrue(160 <= len(features) <= 9600 and len(features) % 20 == 0)

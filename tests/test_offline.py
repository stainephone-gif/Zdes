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

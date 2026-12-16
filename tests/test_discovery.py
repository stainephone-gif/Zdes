"""Изолированные проверки HTTP, SQLite и адаптеров без сети, ключей и платных вызовов."""
import os
import tempfile
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

import httpx
from fastapi.testclient import TestClient

from tools.review_card import review
from zdes import api, db, discovery, importer, osm, ocr, research, wikidata

NAME = 'Иван Петрович Примеров'
TEXT = 'В ЭТОМ ДОМЕ С 1920 ПО 1925 ГОД ЖИЛ ПИСАТЕЛЬ ' + NAME.upper()
FACT = 'Первый роман вышел под псевдонимом.'
BIO = 'Писатель работал в городской газете. Он написал две книги о путешествиях.'
PERSON = wikidata.Person('Q998877', NAME, 1880, 1950, 'писатель',
                         'https://ru.wikipedia.org/w/index.php?oldid=123')
REF = research.Reference(PERSON, FACT + ' ' + BIO, 123)
STORY = research.Story(FACT, BIO, 'test')


class SharedCardTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = str(Path(tmp.name) / 'test.db')
        self.enterContext(patch.multiple(api, DB_PATH=self.path, ALLOW_TEXT_INPUT=True, DISCOVERY=True))
        self.lookup = self.enterContext(patch.object(research, 'lookup', return_value=REF))
        self.generate = self.enterContext(patch.object(research, 'generate', return_value=STORY))
        self.client = self.enterContext(TestClient(api.app))
        self.c = self.enterContext(closing(db.connect(self.path)))

    def scan(self, **changes):
        data = dict(lat=55.740013, lon=37.590015, accuracy=10, contribute=True, text=TEXT)
        data.update(changes)
        r = self.client.post('/v1/recognize', data=data)
        self.assertEqual(r.status_code, 200, r.text)
        return r.json()

    def count(self, table):
        return self.c.execute(f'SELECT count(*) FROM {table}').fetchone()[0]

    def card(self, plaque_id=1):
        r = self.client.get(f'/v1/person/1?plaque_id={plaque_id}')
        self.assertEqual(r.status_code, 200, r.text)
        return r.json()

    def test_shared_across_requests_and_reopen(self):
        self.assertEqual(self.scan()['discovery'], 'new_story')
        card = self.card()
        self.assertEqual(card['card_status'], 'ai_generated')
        self.assertEqual(card['fact'], FACT)
        self.assertEqual(card['short_description'], BIO)
        self.assertEqual(len(card['sources']), 2)
        self.assertEqual(card['content_links'][0]['provider'], 'Литрес')
        self.assertEqual(self.scan(lat=55.74004, contribute=False)['discovery'], 'existing')
        self.assertEqual(self.card(), card)
        self.lookup.assert_called_once_with(NAME)
        self.generate.assert_called_once_with(REF)
        self.assertEqual(self.count('story'), 1)
        self.assertEqual(self.count('plaque'), 1)
        self.assertIsNone(card['plaques'][0]['inscription'])
        self.assertEqual(card['plaques'][0]['lat'], 55.74)
        self.assertFalse(self.c.execute(
            'SELECT 1 FROM recognition_event WHERE lat IS NOT NULL OR lon IS NOT NULL '
            'OR device_id_hash IS NOT NULL OR ocr_text IS NOT NULL OR candidates IS NOT NULL'
        ).fetchone())

    def test_image_path_uses_transcription_not_appended_surname(self):
        fake = ocr.OcrResult(TEXT + ' ПРИМЕРОВ 1920', 30, structured={'full_text': TEXT, 'legible': True})
        engine = ocr.ENGINES[api.OCR_ENGINE]
        with patch.object(engine, 'available', return_value=None), patch.object(engine, 'read', return_value=fake):
            r = self.client.post('/v1/recognize', files={'image': ('photo.jpg', b'fake')},
                                 data=dict(lat=55.74, lon=37.59, accuracy=8, contribute=True))
        self.assertEqual(r.json()['discovery'], 'new_story')

    def test_other_place_same_person_and_editor(self):
        self.scan()
        review(self.c, 1, 'verified', 'редактор')
        result = self.scan(lat=55.7408, text=TEXT.replace('ЖИЛ', 'РАБОТАЛ'))
        self.assertEqual(result['discovery'], 'new_place')
        self.assertEqual(result['candidates'][0]['person']['id'], 1)
        self.assertEqual(self.card(2)['plaques'][0]['relation_type'], 'worked')
        self.assertEqual(self.card(1)['plaques'][0]['relation_type'], 'lived')
        self.assertEqual(self.card(2)['card_status'], 'verified')
        self.assertTrue(self.card(2)['plaques'][0]['provisional'])
        self.assertEqual(self.count('place'), 2)
        self.assertEqual(self.count('person'), 1)
        self.assertEqual(self.client.get('/v1/person/1?plaque_id=99').status_code, 404)
        self.lookup.assert_called_once()
        self.generate.assert_called_once()

    def test_review_hides_disputed_text_and_blocks_new_places(self):
        self.scan()
        review(self.c, 1, 'needs_review', 'редактор')
        self.assertEqual(self.card()['card_status'], 'needs_review')
        self.assertIsNone(self.card()['fact'])
        self.assertIsNone(self.card()['short_description'])
        self.assertEqual(self.scan(lat=55.8)['status'], 'not_found')
        self.assertEqual(self.count('plaque'), 1)
        self.generate.assert_called_once()

    def test_no_consent_bad_precision_or_incomplete_name(self):
        for data in (dict(contribute=False), dict(accuracy=None), dict(accuracy=90), dict(lat=None),
                     dict(text='ЗДЕСЬ ЖИЛ ИВАН ПРИМЕРОВ'), dict(text='ЗДЕСЬ ЖИЛИ ДВА ПИСАТЕЛЯ'),
                     dict(text='ЗДЕСЬ ' + NAME), dict(text='В ЭТОМ ДОМЕ ЖИЛИ ' + NAME)):
            self.assertEqual(self.scan(**data)['status'], 'not_found')
        with patch.object(api, 'DISCOVERY', False):
            self.assertEqual(self.scan()['status'], 'not_found')
        self.lookup.assert_not_called()
        self.generate.assert_not_called()
        self.assertEqual(self.count('person'), 0)

    def test_unknown_source_or_failed_provider_no_partial_card(self):
        self.lookup.return_value = None
        self.assertEqual(self.scan()['status'], 'not_found')
        self.generate.assert_not_called()
        self.lookup.return_value = REF
        self.generate.side_effect = httpx.ReadTimeout('timeout')
        self.assertEqual(self.scan()['status'], 'not_found')
        for table in ('person', 'place', 'plaque', 'story', 'source', 'generation_claim'):
            self.assertEqual(self.count(table), 0)
        self.generate.side_effect = None
        self.assertEqual(self.scan()['discovery'], 'new_story')

    def test_transaction_rollback(self):
        self.c.execute("CREATE TRIGGER fail BEFORE INSERT ON plaque BEGIN SELECT RAISE(ABORT,'fail'); END")
        import sqlite3
        with self.assertRaises(sqlite3.IntegrityError):
            discovery.discover(self.c, NAME, 55.74, 37.59, 'lived')
        for table in ('person', 'place', 'plaque', 'story', 'source', 'generation_claim', 'content_link'):
            self.assertEqual(self.count(table), 0)

    def test_draft_or_archived_never_resurrected(self):
        self.scan()
        for status in ('draft', 'archived'):
            with self.c:
                self.c.execute('UPDATE plaque SET status=?', (status,))
            self.assertEqual(self.scan()['status'], 'not_found')
            self.assertEqual(self.client.get('/v1/person/1').status_code, 404)
            self.assertEqual(self.client.get('/v1/search?q=Иван').json()['items'], [])
        self.assertEqual(self.count('plaque'), 1)

    def test_homonyms_and_group_plaque(self):
        self.scan()
        with self.c:
            self.c.execute("INSERT INTO person (full_name,name_normalized,surname) VALUES (?,?,?)",
                           (NAME, 'ИВАНПЕТРОВИЧПРИМЕРОВ', 'Примеров'))
            self.c.execute('INSERT INTO additional_subject VALUES (1,2)')
        self.assertEqual(self.scan()['status'], 'ambiguous')
        self.assertEqual(self.scan(lat=55.8)['status'], 'not_found')
        self.assertEqual(self.client.get('/v1/person/2?plaque_id=1').status_code, 200)
        self.assertEqual(self.count('story'), 1)
        self.assertEqual(self.count('plaque'), 1)

    def test_import_preserves_existing_publication(self):
        plaque = osm.OsmPlaque('node/7', 55.74, 37.59, TEXT, PERSON.wikidata_id, None, 'Дом 1', None)
        f = {'osm': lambda box: [plaque], 'persons': lambda ids: {PERSON.wikidata_id: PERSON},
             'works': lambda ids: []}
        importer.run_import(self.c, (), fetchers=f)
        with self.c:
            self.c.execute("UPDATE plaque SET status='published'")
            self.c.execute("UPDATE person SET short_description='Редактура',description_status='verified'")
        importer.run_import(self.c, (), fetchers=f)
        self.assertEqual(self.card()['short_description'], 'Редактура')
        self.assertEqual(self.card()['plaques'][0]['address'], 'Дом 1')
        self.assertEqual(self.scan(lat=55.8)['discovery'], 'new_place')
        self.generate.assert_not_called()

    def test_concurrent_scans_share_generation(self):
        barrier = threading.Barrier(2)
        def lookup(name):
            barrier.wait(timeout=5)
            return REF
        self.lookup.side_effect = lookup
        def scan():
            with closing(db.connect(self.path)) as c:
                return discovery.discover(c, NAME, 55.74, 37.59, 'lived')
        with ThreadPoolExecutor(max_workers=2) as pool:
            results = list(pool.map(lambda _: scan(), range(2)))
        self.assertCountEqual(results, [(1, 1, 'new_story'), (1, 1, 'existing')])
        self.generate.assert_called_once()
        self.assertEqual(self.count('generation_claim'), 0)


class ResearchTest(unittest.TestCase):
    def test_full_name_and_reversed_name(self):
        self.assertEqual(research.plaque_name(TEXT), NAME)
        self.assertEqual(research.plaque_name('Здесь жил Примеров Иван Петрович'), NAME)
        self.assertIsNone(research.plaque_name('Примеров Иван Петрович'))

    def test_source_identity_and_ambiguity(self):
        page = dict(title='Примеров, Иван Петрович', lastrevid=123, extract=REF.extract,
                    pageprops={'wikibase_item': PERSON.wikidata_id})
        pages = [page]
        entity = dict(sitelinks={'ruwiki': {'title': page['title']}},
                      claims={'P31': [{'mainsnak': {'datavalue': {'value': {'id': 'Q5'}}}}]})
        def handler(req):
            payload = ({'query': {'pages': pages}} if req.url.host == 'ru.wikipedia.org'
                       else {'entities': {PERSON.wikidata_id: entity}})
            return httpx.Response(200, json=payload)
        client = httpx.Client
        with patch.object(httpx, 'Client', side_effect=lambda **kw: client(
                transport=httpx.MockTransport(handler), **kw)):
            self.assertEqual(research.lookup(NAME).person.wikidata_id, PERSON.wikidata_id)
            pages.append(dict(page, title=page['title'] + ' (поэт)'))
            self.assertIsNone(research.lookup(NAME))
            pages.pop()
            entity['claims'] = {}
            self.assertIsNone(research.lookup(NAME))

    def test_evidence_must_be_in_source(self):
        data = dict(fact=FACT, bio=BIO, fact_evidence=FACT, bio_evidence=BIO)
        with patch.dict(os.environ, ZDES_STORY_MODEL='test', ANTHROPIC_API_KEY='test'), \
                patch.object(httpx, 'post') as post:
            post.return_value.json.return_value = {
                'content': [{'type': 'tool_use', 'name': 'write_card', 'input': data}]}
            self.assertEqual(research.generate(REF), STORY)
            data['fact_evidence'] = 'Придуманное свидетельство, которого нет в статье.'
            with self.assertRaises(ValueError):
                research.generate(REF)

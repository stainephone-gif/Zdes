"""Модель, OAuth и хранилище заменены HTTP-транспортом в памяти."""
import io
import json
import os
import tempfile
import time
import unittest
import uuid
from contextlib import closing
from pathlib import Path
from unittest.mock import patch

import httpx
from PIL import Image
from fastapi.testclient import TestClient

from zdes import api, db, gigachat, ocr, research, wikidata
from zdes.matcher import parse_inscription
from tools.review_card import review

NAME = 'Иван Петрович Примеров'
TEXT = f'Народный артист, {NAME}, жил в этом доме с 1930 по 1940 год'
OCR = dict(full_text=TEXT, name=NAME, legible=True, single_subject=True)
FACT = 'Первая книга вышла в маленькой типографии.'
BIO = 'Писатель несколько лет работал редактором. Он выпустил два сборника.'
QUOTE = 'В 1927 году он выпустил первый сборник рассказов.'
SOURCE = 'https://ru.wikipedia.org/w/index.php?oldid=5'


def completion(data, finish='stop'):
    content = data if isinstance(data, str) else json.dumps(data, ensure_ascii=False)
    return httpx.Response(200, json={'choices': [{'finish_reason': finish,
                                                 'message': {'content': content}}]})


class ClientTests(unittest.TestCase):
    def setUp(self):
        self.requests = []
        self.responses = []
        self.issued = 0

        def handler(req):
            self.requests.append(req)
            if str(req.url) == gigachat.AUTH_URL:
                self.issued += 1
                return httpx.Response(200, json={'access_token': f'token{self.issued}',
                                                 'expires_at': int((time.time() + 1800) * 1000)})
            self.assertEqual(req.headers['authorization'], f'Bearer token{self.issued}')
            return self.responses.pop(0)

        self.giga = gigachat.Client('fake-key', transport=httpx.MockTransport(handler))
        self.addCleanup(self.giga._http.close)

    def test_oauth_refresh_once_then_reuse(self):
        self.responses = [httpx.Response(401), completion({}), completion({})]
        for _ in range(2):
            self.giga.complete('system', 'test', model='test')
        self.assertEqual(self.issued, 2)
        auth = self.requests[0]
        self.assertEqual(auth.headers['authorization'], 'Basic fake-key')
        self.assertEqual(uuid.UUID(auth.headers['RqUID']).version, 4)
        self.assertIn(b'scope=GIGACHAT_API_PERS', auth.content)
        self.assertNotEqual(self.requests[2].headers['RqUID'], auth.headers['RqUID'])

    def test_upload_and_remove(self):
        self.responses = [httpx.Response(200, json={'id': 'file-1'}), completion(OCR),
                          httpx.Response(200, json={'deleted': True})]
        self.assertEqual(self.giga.transcribe(b'image'), OCR)
        self.assertIn(b'general', self.requests[1].content)
        self.assertIn(b'image/jpeg', self.requests[1].content)
        body = json.loads(self.requests[2].content)
        self.assertEqual(body['messages'][-1]['attachments'], ['file-1'])
        self.assertEqual(self.requests[-1].url.path, '/v1/files/file-1/delete')

    def test_remove_even_when_refused_invalid_or_rate_limited(self):
        for failure in [completion({}, 'blacklist'), completion('broken'), httpx.Response(429)]:
            self.responses = [httpx.Response(200, json={'id': 'file-2'}), failure, httpx.Response(200)]
            with self.assertRaises((ValueError, httpx.HTTPError)):
                self.giga.transcribe(b'photo')
            self.assertEqual(self.requests[-1].url.path, '/v1/files/file-2/delete')
        self.assertEqual(self.issued, 1)

    def test_reject_untrusted_file_path(self):
        self.responses = [httpx.Response(200, json={'id': '../bad'})]
        with self.assertRaises(gigachat.GigaError):
            self.giga.transcribe(b'image')
        self.assertEqual(len(self.requests), 2)

    def test_no_credentials(self):
        with self.assertRaises(gigachat.GigaError):
            gigachat.Client('  ')

    def test_image_without_exif(self):
        with tempfile.TemporaryDirectory() as tmp:
            name = Path(tmp) / 'test.webp'
            exif = Image.Exif()
            exif[270] = 'never-share'
            Image.new('RGB', (64, 64)).save(name, exif=exif)
            data = gigachat.jpeg_for_ocr(str(name))
            self.assertTrue(data.startswith(b'\xff\xd8'))
            self.assertNotIn(b'never-share', data)

    def test_failed_upload_is_private_and_removed(self):
        seen = []

        def read(path):
            image = Path(path)
            self.assertEqual(image.name, 'plaque.webp')
            self.assertEqual(image.read_bytes(), b'example')
            seen.append(image)
            return ocr.OcrResult('', 0, error='refused')

        self.enterContext(patch.object(api, 'OCR_ENGINE', 'gigachat'))
        self.enterContext(patch.dict(os.environ, GIGACHAT_CREDENTIALS='fake-key'))
        self.enterContext(patch.object(ocr.ENGINES['gigachat'], 'read', side_effect=read))
        t = self.enterContext(TestClient(api.app))
        result = t.post('/v1/recognize', files={'image': ('personal.WEBP', b'example')})
        self.assertEqual(result.status_code, 503)
        self.assertEqual(len(seen), 1)
        self.assertFalse(seen[0].parent.exists())

    def test_http_round_trip_question_uses_exact_source_and_does_not_write(self):
        tmp = self.enterContext(tempfile.TemporaryDirectory())
        path = Path(tmp) / 'zdes.db'
        self.enterContext(patch.multiple(api, DB_PATH=path, DISCOVERY=True, OCR_ENGINE='gigachat'))
        self.enterContext(patch.dict(os.environ, GIGACHAT_CREDENTIALS='fake-key'))
        self.enterContext(patch.object(gigachat, 'client', return_value=self.giga))
        person = wikidata.Person('Q123', NAME, 1901, 1973, 'писатель', SOURCE)
        ref = research.Reference(person, ' '.join([FACT, BIO, QUOTE]), 5)
        self.enterContext(patch.object(research, 'lookup', return_value=ref))
        t = self.enterContext(TestClient(api.app))
        c = self.enterContext(closing(db.connect(path)))
        buf = io.BytesIO()
        Image.new('RGB', (64, 64)).save(buf, format='WEBP')
        self.responses = [
            httpx.Response(200, json={'id': 'file-1'}), completion(OCR), httpx.Response(200),
            completion(dict(fact=FACT, bio=BIO, fact_evidence=FACT, bio_evidence=BIO)),
            completion(dict(answer='В 1927 году.', source_id=0, quote=QUOTE)),
            completion(dict(answer='В 1980 году.', source_id=0, quote='Не существующая в статье цитата')),
            completion(dict(answer='Без подтверждения', source_id=99, quote=QUOTE)),
        ]
        result = t.post('/v1/recognize', files={'image': ('test.webp', buf.getvalue())},
                        data=dict(lat=55.1234, lon=37.1234, accuracy=5, contribute=True))
        self.assertEqual(result.json()['discovery'], 'new_story')
        card = t.get('/v1/person/1').json()
        self.assertTrue(card['can_ask'])
        with patch.object(api, 'ALLOW_TEXT_INPUT', True):
            again = t.post('/v1/recognize', data={'text': 'Здесь жил ' + NAME}).json()
            self.assertEqual(again['discovery'], 'existing')
            self.assertEqual(again['candidates'][0]['person']['id'], 1)
        self.assertEqual(card['plaques'][0]['relation_years'], '1930–1940')
        payload = dict(question='В каком году появился сборник?', plaque_id=1)
        first = t.post('/v1/person/1/ask', json=payload).json()
        self.assertEqual(first['source']['url'], SOURCE)
        self.assertEqual(first['quote'], QUOTE)
        self.assertNotIn(b'55.1234', self.requests[-1].content)
        self.assertNotIn(b'attachments', self.requests[-1].content)
        for _ in range(2):
            self.assertEqual(t.post('/v1/person/1/ask', json=payload).json()['status'], 'insufficient')
        self.assertEqual(t.get('/v1/person/1').json(), card)
        self.assertEqual(t.post('/v1/person/1/ask', json=dict(payload, plaque_id=8)).status_code, 404)
        self.assertEqual(t.post('/v1/person/1/ask', json=dict(payload, question=' ')).status_code, 422)
        self.assertEqual(t.post('/v1/person/1/ask', json=dict(payload, question='x'*501)).status_code, 422)
        review(c, 1, 'needs_review', 'test')
        self.assertEqual(t.post('/v1/person/1/ask', json=payload).json()['status'], 'insufficient')
        self.assertEqual(c.execute('SELECT count(*) FROM story').fetchone()[0], 1)
        self.assertEqual(c.execute('SELECT count(*) FROM recognition_event').fetchone()[0], 2)
        self.assertFalse(self.responses)


class InscriptionTests(unittest.TestCase):
    def test_place_dates_do_not_absorb_other_dates(self):
        for text, relation, years in [
            ('Участник войны 1941–1945 годов. Жил в этом доме с 1956 по 1999 год', 'lived', '1956–1999'),
            ('Здесь жил и работал художник. 1858–1923', 'lived_worked', None),
            ('В этом доме в 1937–1941 годах жил и работал художник', 'lived_worked', '1937–1941'),
            ('В этом здании с 1925 года по 1929 год работал', 'worked', '1925–1929'),
            ('В этом здании\nс 1949 по 1975 год\nпредседателем исполкома работала', 'worked', '1949–1975'),
            ('Окончил в 1940 году размещавшийся в этом здании институт', 'studied', None),
            ('Последний московский адрес поэта. 8 августа 1941 года', 'last_address', None),
            ('Жил в этом доме с 1990 по 1980 год', 'lived', None),
        ]:
            with self.subTest(text=text):
                p = parse_inscription(text)
                self.assertEqual((p.relation, p.period_label), (relation, years))

    def test_vision_name_must_be_in_inscription(self):
        text = 'Директор музея имени А. С. Пушкина. Примерова Ирина Александровна жила в этом доме'
        self.assertEqual(research.plaque_name(text, 'Примерова Ирина Александровна'),
                         'Ирина Александровна Примерова')
        self.assertIsNone(research.plaque_name(text, 'Александр Сергеевич Пушкин'))
        self.assertIsNone(research.plaque_name(text, 'Ирина Примерова'))
        self.assertIsNone(research.plaque_name(text, ''))

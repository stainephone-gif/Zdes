"""Фото проверяются по закрытой разметке file,surname (UTF-8), без координат."""
import argparse
import csv
from pathlib import Path
import subprocess
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from zdes.matcher import Candidate, rank  # noqa: E402
from zdes.ocr import ENGINES  # noqa: E402


def run(args):
    with args.truth.open(encoding='utf-8-sig') as f:
        rows = list(csv.DictReader(f))
    if not rows or not all(row.get('file') and row.get('surname') for row in rows):
        raise ValueError('Нужна непустая разметка с колонками file,surname')
    paths = [(args.photos / row['file']).resolve() for row in rows]
    if any(not p.is_relative_to(args.photos.resolve()) or not p.is_file() for p in paths):
        raise ValueError('Проверьте пути фотографий')
    names = sorted({row['surname'] for row in rows})
    candidates = [Candidate(n, n, distance_m=75) for n in names]
    results = []
    for row, path in zip(rows, paths):
        error = None
        if args.engine == 'gigachat':
            result = ENGINES['gigachat'].read(path)
            text, error = result.text, result.error
            if not result.structured.get('single_subject'):
                text = ''
        else:
            text = subprocess.check_output(
                ['tesseract', str(path), 'stdout', '-l', 'rus', '--psm', str(args.psm)],
                text=True, timeout=45)
        status, scores = rank(text, candidates, radius_m=150)
        top = scores[0][1].surname if status != 'not_found' else ''
        results.append({'file': row['file'], 'surname': row['surname'], 'top': top,
                        'status': 'error' if error else status,
                        'correct_auto': int(status == 'matched' and top == row['surname'])})
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open('w', encoding='utf-8-sig', newline='') as output:
        writer = csv.DictWriter(output, fieldnames=results[0])
        writer.writeheader()
        writer.writerows(results)
    print('Снимков', len(rows), 'фамилий', len(names),
          'верно открыто', sum(r['correct_auto'] for r in results),
          'ложных открытий', sum(r['status'] == 'matched' and not r['correct_auto'] for r in results),
          'отказов API', sum(r['status'] == 'error' for r in results))
    return int(any(r['status'] == 'error' for r in results))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--photos', required=True, type=Path)
    parser.add_argument('--truth', required=True, type=Path)
    parser.add_argument('--engine', choices=['tesseract', 'gigachat'], default='tesseract')
    parser.add_argument('--psm', type=int, default=6)
    parser.add_argument('--out', type=Path, default=Path('bench_results.csv'))
    parser.add_argument('--send-to-gigachat', action='store_true')
    args = parser.parse_args()
    if args.engine == 'gigachat':
        if not args.send_to_gigachat:
            parser.error('Для передачи фотографий во внешний API укажите --send-to-gigachat')
        if reason := ENGINES['gigachat'].available():
            parser.error(reason)
    raise SystemExit(run(args))

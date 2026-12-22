"""Recompute trace statistics from numeric, submission-ordered records."""
import argparse
import collections
import csv
import statistics
import sys


def summary(samples):
    if not samples:
        return '', ''
    samples.sort()
    return statistics.median(samples), samples[(95 * len(samples) - 1) // 100]


def report(records):
    for record in records:
        if record.startswith('#'):
            print(record.strip(), file=sys.stderr)
            continue
        yield record


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    cli.add_argument('file')
    cli.add_argument('--first', type=int, default=0, help='first submission frame, inclusive')
    cli.add_argument('--last', type=int, help='last submission frame, inclusive')
    cli.add_argument('--call', type=int, help='world call, 0 for work outside views')
    opts = cli.parse_args()
    groups = collections.defaultdict(lambda: ([], [], collections.Counter()))
    fields = ['session', 'connection', 'context', 'mode', 'stage', 'kind', 'variant', 'pass', 'width', 'height', 'output']
    with open(opts.file, encoding='utf8') as stream:
        rows = csv.DictReader(report(stream))
        if 'item' in (rows.fieldnames or []):
            fields.insert(fields.index('pass'), 'item')
        for row in rows:
            frame = int(row['frame'])
            if frame < opts.first or opts.last is not None and frame > opts.last:
                continue
            if opts.call is not None and int(row['call']) != opts.call:
                continue
            key = tuple(row[field] for field in fields)
            cpu, gpu, gaps = groups[key]
            cpu.append(int(row['cpuEnd']) - int(row['cpuStart']))
            status = row['status']
            if status in ('OK', 'LOCAL'):
                if not row['gpuStart'] or not row['gpuEnd']:
                    gaps['MISSING'] += 1
                    continue
                start, end = int(row['gpuStart']), int(row['gpuEnd'])
                if 0 < start <= end:
                    gpu.append(end - start)
                else:
                    gaps['CLOCK'] += 1
            elif status != 'CPU':
                gaps[status] += 1
    writer = csv.writer(sys.stdout, lineterminator='\n')
    writer.writerow([*fields, 'count', 'cpuMedianNs', 'cpuP95Ns', 'validGpu', 'gpuMedianNs', 'gpuP95Ns', 'gaps'])
    for key, (cpu, gpu, gaps) in sorted(groups.items()):
        writer.writerow([*key, len(cpu), *summary(cpu), len(gpu), *summary(gpu),
                         ' '.join(f'{reason}={count}' for reason, count in sorted(gaps.items()))])


if __name__ == '__main__':
    main()

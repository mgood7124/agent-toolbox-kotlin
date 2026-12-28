import json
import subprocess
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from cache_target import audit, audit_ledger, interval_metrics, metrics


class CacheTargetTest(unittest.TestCase):
    def sample(self, rows, shard=1):
        with TemporaryDirectory() as folder:
            path = Path(folder) / f'oa_flow_s_{shard:06d}.jsonl'
            path.write_text(''.join(json.dumps(row) + '\n' for row in rows), encoding='utf-8')
            return audit([path])

    def test_integer_cutoff(self):
        for hit in (9899, 9900, 9901):
            m = metrics(10000, hit)
            self.assertEqual(hit >= 9900, m['meets_target'])
            self.assertEqual(max(0, 9900-hit), m['deficit'])
        self.assertFalse(metrics(101, 99)['meets_target'])

    def test_weighted_cold_start_unknown_and_interleaved_session(self):
        report = self.sample([
            dict(seq=12, prompt=100, cacheHit=0),
            dict(seq=15, prompt=90000, cacheHit=-1),
            dict(seq=21, prompt=9900, cacheHit=9900, cacheStatPrompt=10000, cacheStatHit=9900),
        ])
        self.assertEqual((2, 1, 1), (report['reported'], report['unknown'], report['zero_hits']))
        self.assertEqual('99.0000', report['percent'])
        self.assertTrue(report['meets_target'])
        self.assertIsNone(report['session_target'])

    def test_missing_tail_cannot_claim_session_success(self):
        with TemporaryDirectory() as folder:
            first = Path(folder) / 'oa_flow_s_000001.jsonl'
            last = Path(folder) / 'oa_flow_s_000002.jsonl'
            ledger = Path(folder) / 'oa_ledger_s.json'
            first.write_text(json.dumps(dict(seq=1, prompt=100, cacheHit=100,
                                             cacheStatPrompt=100, cacheStatHit=100)))
            last.write_text(json.dumps(dict(seq=2, prompt=100, cacheHit=0,
                                            cacheStatPrompt=200, cacheStatHit=100)))
            ledger.write_text(json.dumps(dict(version=2, seq=2, cachePrompt=200, cacheHit=100)))
            partial = audit([first], ledger)
            self.assertTrue(partial['meets_target'])
            self.assertIsNone(partial['session_target'])
            self.assertFalse(partial['ledger']['session_target'])
            self.assertIs(audit([first, last], ledger)['session_target'], False)
            with self.assertRaises(ValueError):
                audit([first], Path(folder) / 'oa_ledger_other.json')

    def test_incomplete_shards_cannot_pass(self):
        row = dict(seq=4, prompt=100, cacheHit=100)
        self.assertIsNone(self.sample([row])['session_target'])
        row.update(cacheStatPrompt=1000, cacheStatHit=900)
        self.assertIsNone(self.sample([row])['session_target'])
        row.update(cacheStatPrompt=100, cacheStatHit=100)
        self.assertIsNone(self.sample([row], 2)['session_target'])

    def test_ledger_uses_only_reported_input(self):
        with TemporaryDirectory() as folder:
            path = Path(folder) / 'ledger.json'
            row = dict(version=2, seq=123, cumulative=9999999, cachePrompt=10000, cacheHit=9900)
            path.write_text(json.dumps(row))
            report = audit_ledger(path)
            self.assertTrue(report['session_target'])
            self.assertIsNone(report['unknown'])
            for patch in (dict(version=1), dict(cachePrompt=0), dict(cacheHit=10001)):
                path.write_text(json.dumps(dict(row, **patch)))
                with self.assertRaises(ValueError):
                    audit_ledger(path)

    def test_interval_success_does_not_override_whole_session_failure(self):
        with TemporaryDirectory() as folder:
            old = Path(folder) / 'before' / 'oa_ledger_s.json'
            old.parent.mkdir()
            new = Path(folder) / old.name
            old.write_text(json.dumps(dict(version=2, seq=7, cachePrompt=10000, cacheHit=9000)))
            new.write_text(json.dumps(dict(version=2, seq=12, cachePrompt=20000, cacheHit=18900)))
            result = subprocess.run([sys.executable, str(Path(__file__).with_name('cache_target.py')),
                                     '--baseline', str(old), '--ledger', str(new)],
                                    text=True, capture_output=True)
            self.assertEqual(1, result.returncode, result.stderr)
            data = json.loads(result.stdout)
            self.assertFalse(data['session_target'])
            self.assertEqual('94.5000', data['percent'])
            self.assertEqual('99.0000', data['interval']['percent'])
            self.assertTrue(data['interval']['meets_target'])
            with self.assertRaises(ValueError):
                interval_metrics(new, old, audit_ledger(old))
            with self.assertRaises(ValueError):
                interval_metrics(old, new.with_name('oa_ledger_other.json'), audit_ledger(new))
            with self.assertRaises(ValueError):
                interval_metrics(old, new, dict(through_seq=15, prompt=10100, hit=9300))

    def test_comparison_summary_is_private_and_does_not_change_accounting(self):
        private = 'private-fixture'
        data = self.sample([
            dict(seq=1, prompt=1000, cacheHit=0, reqText=private),
            dict(seq=2, prompt=1100, cacheHit=896, cacheComparison=dict(kind='append', reference64=960)),
            dict(seq=3, prompt=1200, cacheHit=0, cacheComparison=dict(
                kind='config_changed', fields=['reasoning', private], firstChangedIndex=260)),
            dict(seq=4, prompt=1300, cacheHit=-1, cacheComparison=dict(kind='same')),
            dict(seq=5, prompt=1400, cacheHit=1280, cacheComparison=dict(kind=private)),
        ])
        grouped = data['by_comparison']
        self.assertEqual(64, grouped['append']['shortfall64'])
        self.assertEqual(204, grouped['append']['miss'])
        self.assertEqual(2, grouped['unknown']['rounds'])
        self.assertNotIn('same', grouped)
        self.assertEqual(data['miss'], sum(group['miss'] for group in grouped.values()))
        self.assertEqual(260, data['largest_misses'][0]['firstChangedIndex'])
        self.assertEqual(['reasoning'], data['largest_misses'][0]['fields'])
        self.assertNotIn(private, json.dumps(data))

    def test_prefix_cache_view_excludes_cold_start_and_rewrites(self):
        data = self.sample([
            # Cold start: no reusable prefix, must not drag the prefix metric down.
            dict(seq=1, prompt=1000, cacheHit=0),
            dict(seq=2, prompt=1100, cacheHit=896,
                 cacheComparison=dict(kind='append', reference64=960)),
            # History rewrite: no reusable prefix either.
            dict(seq=3, prompt=1200, cacheHit=0,
                 cacheComparison=dict(kind='history_changed', firstChangedIndex=260)),
            dict(seq=4, prompt=1300, cacheHit=1280,
                 cacheComparison=dict(kind='same', reference64=1280)),
        ])
        pc = data['prefix_cache']
        self.assertEqual(2, pc['rounds'])
        self.assertEqual(2240, pc['reusable'])
        self.assertEqual(2176, pc['hit'])
        self.assertEqual(64, pc['miss'])
        self.assertEqual(1, pc['perfect_rounds'])
        self.assertEqual(1, pc['shortfall_rounds'])
        self.assertFalse(pc['meets_target'])
        # The whole-input target is unchanged by adding this view.
        self.assertEqual('47.3043', data['percent'])

    def test_prefix_only_cli_uses_reusable_prefix_verdict(self):
        with TemporaryDirectory() as folder:
            base = Path(folder)
            shard = base / 'oa_flow_s_000001.jsonl'
            ledger = base / 'oa_ledger_s.json'
            rows = [
                # 冷启动 + 两轮可复用前缀全部命中：总输入命中率必然 <99%，但前缀是 100%。
                dict(seq=1, prompt=1000, cacheHit=0),
                dict(seq=2, prompt=1100, cacheHit=960,
                     cacheComparison=dict(kind='append', reference64=960)),
                dict(seq=3, prompt=1200, cacheHit=1088,
                     cacheComparison=dict(kind='append', reference64=1088),
                     cacheStatPrompt=3300, cacheStatHit=2048),
            ]
            shard.write_text(''.join(json.dumps(row) + '\n' for row in rows), encoding='utf-8')
            ledger.write_text(json.dumps(dict(version=2, seq=3, cachePrompt=3300, cacheHit=2048)),
                              encoding='utf-8')
            script = str(Path(__file__).with_name('cache_target.py'))
            default = subprocess.run([sys.executable, script, str(shard), '--ledger', str(ledger)],
                                     text=True, capture_output=True)
            prefix = subprocess.run([sys.executable, script, str(shard), '--ledger', str(ledger),
                                     '--prefix-only'], text=True, capture_output=True)
            self.assertEqual(1, default.returncode, default.stderr)
            self.assertEqual(0, prefix.returncode, prefix.stderr)
            data = json.loads(prefix.stdout)
            self.assertTrue(data['prefix_cache']['meets_target'])
            self.assertEqual('100.0000', data['prefix_cache']['percent'])
            self.assertFalse(data['session_target'])

    def test_bad_or_duplicate_counts(self):
        row = dict(seq=1, prompt=100, cacheHit=91)
        for rows in ([row, row], [dict(row, cacheHit=101)], [dict(row, cacheHit=-1)]):
            with self.assertRaises(ValueError):
                self.sample(rows)


if __name__ == '__main__':
    unittest.main()

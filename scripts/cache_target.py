"""Check the 99% weighted input target for one session's JSONL shards.

Use --ledger with the session's latest v2 ledger for the session result.
--baseline accepts an older copy of the same ledger in a different directory.
It adds interval metrics without changing the whole-session verdict.
Optional JSONL shards give a separate sample and can be checked against it.
Only seq, prompt and cacheHit are required for sample statistics.
Exit codes are 0 for target met, 1 for below, 2 for unverified or invalid input.

The report also splits out ``prefix_cache``: for rounds whose request shape is
``append``/``same``, how much of the previous request's reusable prefix was
actually cache-hit (64-token aligned). This is the metric that can reach 100%;
whole-input hit rate is bounded by cold starts and newly appended tokens.
Use ``--prefix-only`` to make that 100% reusable-prefix target (instead of the
whole-input 99% target) decide the exit code.
"""
import argparse
import json
from pathlib import Path
import re


def metrics(prompt, hit):
    if prompt <= 0 or not 0 <= hit <= prompt:
        raise ValueError('invalid token totals')
    miss = prompt - hit
    budget = prompt // 100
    return dict(prompt=prompt, hit=hit, miss=miss, budget=budget,
                percent=f'{hit * 1000000 // prompt / 10000:.4f}',
                deficit=max(0, miss - budget), meets_target=miss <= budget)


def audit_ledger(path):
    with path.open(encoding='utf-8') as stream:
        ledger = json.load(stream)
    keys = ('version', 'seq', 'cachePrompt', 'cacheHit')
    if not isinstance(ledger, dict) or any(type(ledger.get(k)) is not int for k in keys):
        raise ValueError('账本缺少有效的版本、序号或缓存累计值')
    if ledger['version'] != 2 or ledger['seq'] <= 0:
        raise ValueError('需要已记账的 v2 会话账本')
    stats = metrics(ledger['cachePrompt'], ledger['cacheHit'])
    stats.update(source='ledger', through_seq=ledger['seq'], reported=None, unknown=None,
                 session_target=stats['meets_target'])
    return stats


def interval_metrics(baseline_path, ledger_path, current):
    # The ledger does not include a session ID. Require matching original names.
    if (not re.fullmatch(r'.+_ledger_.+\.json', ledger_path.name) or
            baseline_path.name != ledger_path.name):
        raise ValueError('请保留同一会话两份账本的原始文件名，分别存放在两个目录')
    before = audit_ledger(baseline_path)
    if current['through_seq'] <= before['through_seq']:
        raise ValueError('最新账本序号必须大于基线序号')
    prompt = current['prompt'] - before['prompt']
    hit = current['hit'] - before['hit']
    if prompt <= 0 or not 0 <= hit <= prompt:
        raise ValueError('累计值回退或没有新增有效输入，无法比较')
    return dict(after_seq=before['through_seq'], through_seq=current['through_seq'],
                **metrics(prompt, hit))


def comparison_details(row, prompt, hit):
    """Allow only known diagnostic labels and counts. No request text or field values."""
    detail = row.get('cacheComparison')
    if not isinstance(detail, dict):
        return {'kind': 'unknown'}
    kind = detail.get('kind')
    if kind not in ('append', 'same', 'history_changed', 'config_changed',
                    'protocol_changed', 'no_baseline'):
        return {'kind': 'unknown'}
    out = {'kind': kind}
    if kind == 'config_changed' and isinstance(detail.get('fields'), list):
        out['fields'] = [key for key in ('model', 'instructions', 'tools', 'reasoning',
                         'reasoning_effort', 'thinking', 'tool_choice') if key in detail['fields']]
    index = detail.get('firstChangedIndex')
    if kind in ('history_changed', 'config_changed') and type(index) is int and index >= 0:
        out['firstChangedIndex'] = index
    ref = detail.get('reference64')
    if (kind in ('append', 'same') and type(ref) is int and 0 <= ref <= prompt
            and ref % 64 == 0 and hit >= 0):
        out['reference64'] = ref
        out['shortfall64'] = max(0, ref - hit)
    return out


def audit(paths, ledger_path=None):
    shards, rows, sessions = set(), {}, set()
    comparisons = {}
    prefixes = set()
    last_totals = None
    for path in paths:
        match = re.fullmatch(r'(.+_flow_.+)_(\d{6})\.jsonl', path.name)
        if match:
            prefixes.add(match[1])
            shards.add(int(match[2]))
        else:
            prefixes.add(None)
        with path.open(encoding='utf-8') as stream:
            for number, line in enumerate(stream, 1):
                if not line.strip():
                    continue
                try:
                    row = json.loads(line)
                    seq, prompt, hit = (row[k] for k in ('seq', 'prompt', 'cacheHit'))
                    if any(type(n) is not int for n in (seq, prompt, hit)):
                        raise ValueError
                    if seq <= 0 or prompt < 0 or not -1 <= hit <= prompt or seq in rows:
                        raise ValueError
                    if row.get('sessionId'):
                        sessions.add(row['sessionId'])
                    rows[seq] = (prompt, hit)
                    comparisons[seq] = comparison_details(row, prompt, hit)
                    if 'cacheStatPrompt' in row and 'cacheStatHit' in row:
                        totals = (seq, row['cacheStatPrompt'], row['cacheStatHit'])
                        if last_totals is None or seq > last_totals[0]:
                            last_totals = totals
                except (KeyError, TypeError, ValueError):
                    raise ValueError(f'第 {number} 行计数异常或 seq 重复') from None
    if len(sessions) > 1 or len(prefixes) > 1:
        raise ValueError('请一次检查一个会话')
    valid = {k: (p, h) for k, (p, h) in rows.items() if p and h >= 0}
    if not valid:
        raise ValueError('没有有效的缓存用量')
    prompt = sum(p for p, _ in valid.values())
    hit = sum(h for _, h in valid.values())
    stats = metrics(prompt, hit)
    warnings = []
    if not shards or min(shards) != 1 or len(shards) != max(shards):
        warnings.append('无法确认分片完整')
    # seq is process-wide. Another session can occupy intervening sequence IDs.
    if (last_totals != (max(rows), prompt, hit) or
            any(type(n) is not int for n in last_totals)):
        warnings.append('末轮累计数缺失或与可见用量不一致')
    # Even a contiguous sample can lack the final shards. Never infer the session
    # result from the sample's final cumulative counters alone.
    stats.update(source='sample', through_seq=max(rows), reported=len(valid),
                 unknown=sum(h == -1 for _, h in rows.values()),
                 zero_hits=sum(h == 0 for _, h in valid.values()), warnings=warnings,
                 session_target=None)
    if ledger_path is None:
        warnings.append('仅统计可见样本，整场验收需提供最新会话账本')
    else:
        prefix = next(iter(prefixes))
        if not prefix or ledger_path.name != prefix.replace('_flow_', '_ledger_', 1) + '.json':
            raise ValueError('账本与流水的会话标识不一致')
        ledger = audit_ledger(ledger_path)
        stats['ledger'] = ledger
        if (ledger['through_seq'], ledger['prompt'], ledger['hit']) != (max(rows), prompt, hit):
            warnings.append('账本与样本的末轮序号或用量不一致，请核查分片范围')
        if not warnings:
            stats['session_target'] = ledger['session_target']
    # These are observed changes, not proof that a change caused every miss.
    grouped = {}
    for seq, (p, h) in valid.items():
        info = comparisons[seq]
        group = grouped.setdefault(info['kind'], dict(rounds=0, prompt=0, hit=0, miss=0))
        group['rounds'] += 1
        group['prompt'] += p
        group['hit'] += h
        group['miss'] += p - h
        if 'shortfall64' in info:
            group['reference_rounds'] = group.get('reference_rounds', 0) + 1
            group['shortfall64'] = group.get('shortfall64', 0) + info['shortfall64']
    # Reusable-prefix view: only rounds whose shape is actually append/same
    # carry reference64. Cold starts, config changes and history rewrites have
    # no reusable prefix and are therefore not counted in this denominator.
    prefix_rounds = prefix_reusable = prefix_hit = 0
    prefix_shortfall_rounds = 0
    for seq, (p, h) in valid.items():
        info = comparisons[seq]
        ref = info.get('reference64')
        if type(ref) is not int or ref <= 0:
            continue
        prefix_rounds += 1
        prefix_reusable += ref
        hit = min(ref, h)
        prefix_hit += hit
        if hit < ref:
            prefix_shortfall_rounds += 1
    prefix_miss = prefix_reusable - prefix_hit
    prefix_percent = (
        f'{prefix_hit * 1000000 // prefix_reusable / 10000:.4f}'
        if prefix_reusable > 0 else None
    )
    stats['prefix_cache'] = dict(
        rounds=prefix_rounds,
        reusable=prefix_reusable,
        hit=prefix_hit,
        miss=prefix_miss,
        percent=prefix_percent,
        perfect_rounds=prefix_rounds - prefix_shortfall_rounds,
        shortfall_rounds=prefix_shortfall_rounds,
        meets_target=(prefix_miss == 0) if prefix_rounds > 0 else None,
    )
    stats['by_comparison'] = grouped
    stats['largest_misses'] = [dict(seq=i, miss=valid[i][0] - valid[i][1], **comparisons[i])
                               for i in sorted(valid, key=lambda k: (valid[k][1] - valid[k][0], k))[:5]]
    return stats


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--ledger', type=Path)
    parser.add_argument('--baseline', type=Path)
    parser.add_argument(
        '--prefix-only', action='store_true',
        help='只按可复用前缀命中率 100% 判定退出码（需要会话流水分片）',
    )
    parser.add_argument('shards', type=Path, nargs='*')
    args = parser.parse_args()
    if not args.ledger and not args.shards:
        parser.error('请提供一个会话的流水分片或 --ledger 账本')
    if args.baseline and not args.ledger:
        parser.error('--baseline 必须搭配 --ledger 使用')
    try:
        if args.prefix_only and not args.shards:
            parser.error('--prefix-only 需要会话流水分片（账本没有逐轮形状）')
        report = audit(args.shards, args.ledger) if args.shards else audit_ledger(args.ledger)
        if args.baseline:
            report['interval'] = interval_metrics(args.baseline, args.ledger, report.get('ledger', report))
    except (OSError, ValueError) as error:
        parser.error(str(error))
    print(json.dumps(report, ensure_ascii=False, indent=2))
    verdict = report.get('prefix_cache', {}).get('meets_target') if args.prefix_only else report['session_target']
    raise SystemExit({True: 0, False: 1, None: 2}[verdict])

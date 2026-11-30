"""Offline CSV analysis: python tools/analyze.py samples.csv [output.html]. Standard library only."""
import csv, html, math, statistics, sys
from pathlib import Path
CELLS = [f'{r}{c}' for r in 'ABC' for c in '123']
METRICS = [('ph','pH'), ('relative_turbidity_index','Relative turbidity index (not NTU)'), ('temperature_c','Temperature (°C)')]
def load(path):
    with open(path, encoding='utf-8-sig', newline='') as f:
        reader=csv.DictReader(f)
        required={'cell',*(key for key,_ in METRICS)}
        if not required.issubset(reader.fieldnames or []): raise ValueError('Missing AquaMapper CSV columns')
        rows=[]
        for line,row in enumerate(reader,2):
            if row['cell'] not in CELLS: raise ValueError(f'Invalid cell at row {line}')
            out={'cell':row['cell']}
            for key,_ in METRICS:
                val=(row[key] or '').strip(); x=float(val) if val else None
                if x is not None and not math.isfinite(x): raise ValueError(f'Nonfinite {key} at row {line}')
                out[key]=x
            rows.append(out)
        return rows
def aggregate(rows,key):
    result={}
    for c in CELLS:
        a=[r[key] for r in rows if r['cell']==c and r[key] is not None]
        result[c]=(statistics.mean(a),statistics.stdev(a) if len(a)>1 else None,len(a)) if a else None
    return result
def render(rows,source):
    body=f'<h1>AquaMapper spatial analysis</h1><p>Input: {html.escape(source)} | {len(rows)} records. Colors represent relative values, not safety. If input is example data, outputs are illustrative only.</p>'
    for key,label in METRICS:
        a=aggregate(rows,key); values=[v[0] for v in a.values() if v];lo=min(values,default=0);hi=max(values,default=0)
        body+=f'<section><h2>{label}</h2><div class="grid">'
        for c,v in a.items():
            if v:
                q=(v[0]-lo)/(hi-lo) if hi>lo else .5; color=f'hsl({215-45*q:.0f} 58% {90-30*q:.0f}%)'; sd=f'{v[1]:.2f}' if v[1] is not None else 'n/a'; t=f'<b>{v[0]:.2f}</b><small>n={v[2]} | SD={sd}</small>'
            else: color='#e8edf0';t='<b>—</b><small>No data</small>'
            body+=f'<div style="background:{color}">{c}{t}</div>'
        body+='</div><p>'+ (f'Observed cell means: {lo:.2f} to {hi:.2f}.' if values else 'No calibrated values available.')+'</p></section>'
    return '<!doctype html><html><meta charset="utf-8"><title>AquaMapper analysis</title><style>body{font:16px system-ui;margin:30px auto;max-width:900px;padding:0 15px;color:#17384b}section{border:1px solid #ccdce4;border-radius:12px;padding:16px;margin:18px 0}.grid{display:grid;grid-template-columns:repeat(3,1fr);gap:5px}.grid div{text-align:center;padding:14px;border-radius:6px}.grid b,.grid small{display:block}.grid b{font-size:26px}</style>'+body+'</html>'
if __name__=='__main__':
    if len(sys.argv)<2: raise SystemExit(__doc__)
    src=Path(sys.argv[1]); dest=Path(sys.argv[2]) if len(sys.argv)>2 else Path('AquaMapper_analysis.html'); dest.write_text(render(load(src),src.name),encoding='utf-8');print(dest.resolve())

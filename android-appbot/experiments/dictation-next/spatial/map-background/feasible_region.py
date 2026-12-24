#!/usr/bin/env python3
"""Bounded sampled feasible region from known synthetic 2-mic poses, review only."""

from pathlib import Path
import sys

# Bare-Python CI invokes scripts without arguments. Do not load optional
# scientific/native dependencies for usage or a forbidden checkout run.
if __name__ == '__main__':
    _argv = sys.argv[1:]
    if not _argv or _argv in (['--help'], ['-h']):
        print('Usage: python feasible_region.py --test | --run (scratch only)')
        raise SystemExit(0)
    if '--run' in _argv and any(
        (p / '.git').is_file() or (p / '.git' / 'HEAD').is_file()
        for p in (*Path(__file__).resolve().parents, Path.cwd(), *Path.cwd().parents)
    ):
        raise SystemExit('Refusing --run inside Git checkout; copy to scratch first.')

import json
import unittest
import numpy as np

FS, C, BASELINE, STEP = 16000., 343., .15, .2
AXES = tuple(np.round(np.arange(-v, v + STEP / 2, STEP), 5) for v in (3., 3., 2.))
SHAPE = tuple(len(a) for a in AXES)
GRID = np.stack(np.meshgrid(*AXES, indexing='ij'), axis=-1).reshape(-1, 3)
IDX = np.indices(SHAPE).reshape(3, -1).T
NOW, MAX_AGE, MAX_SKEW = 1000, 2000, 100
FRAME, CLOCK, CALIBRATION, TRACK = 'synthetic-world', 'synthetic-clock', 'synthetic-calibration', 'synthetic-associated-source'


def delay(points, pair):
    return (np.linalg.norm(points - pair[0], axis=-1) - np.linalg.norm(points - pair[1], axis=-1)) * FS / C


def valid_observation(obs, now):
    """Coordinates and association are prerequisites, not established by this solver."""
    if not isinstance(obs, dict) or any(obs.get(k) != value for k, value in (
            ('frame', FRAME), ('clock', CLOCK), ('calibration', CALIBRATION), ('track', TRACK))):
        return False
    if obs.get('calibrated') is not True or obs.get('associated') is not True:
        return False
    try:
        pair = np.asarray(obs['pair'], dtype=float)
        ts, pose_ts = float(obs['timestamp_ms']), float(obs['pose_timestamp_ms'])
        q, value = float(obs['confidence']), float(obs['delay_samples'])
        return (pair.shape == (2, 3) and np.isfinite(pair).all() and
                abs(np.linalg.norm(pair[1]-pair[0])-BASELINE) < 1e-8 and
                np.isfinite([ts, pose_ts, q, value]).all() and .75 <= q <= 1 and
                0 <= now-ts <= MAX_AGE and 0 <= now-pose_ts <= MAX_AGE and
                abs(ts-pose_ts) <= MAX_SKEW and abs(value) <= BASELINE * FS/C + 1e-8)
    except (KeyError, ValueError, TypeError):
        return False


def geometry(pairs):
    """Endpoint rank guards planar/reflection ambiguity; rank alone is not sufficient."""
    pts = np.asarray(pairs).reshape(-1, 3)
    singular = np.linalg.svd(pts-pts.mean(axis=0), compute_uv=False)
    if singular[0] < 1e-8:
        return 0
    return int(np.count_nonzero(singular / singular[0] > .02))


def jacobian_ratio(points, pairs, qualities):
    """Least/most singular-value ratio of weighted local TDOA derivative, not probability."""
    rows = []
    for pair, q in zip(pairs, qualities):
        a, b = points - pair[0], points - pair[1]
        na, nb = np.linalg.norm(a, axis=-1), np.linalg.norm(b, axis=-1)
        # At a microphone the derivative is undefined; mark it as locally unobservable.
        good = (na > 1e-8) & (nb > 1e-8)
        row = (a/np.maximum(na[:, None],1e-8)-b/np.maximum(nb[:, None],1e-8))*FS/C*np.sqrt(q)
        rows.append(np.where(good[:,None],row,0.))
    mat = np.stack(rows, axis=1)
    if len(rows)<3:
        return np.zeros(len(points))
    singular = np.linalg.svd(mat, compute_uv=False)
    return singular[:, -1]/np.maximum(singular[:,0], 1e-8)


def components(indices):
    """26-neighbour grid components; separated branches are never averaged."""
    remaining = set(map(tuple,indices.tolist()))
    offsets = [(a,b,c) for a in (-1,0,1) for b in (-1,0,1) for c in (-1,0,1) if a or b or c]
    sizes=[]
    while remaining:
        stack=[remaining.pop()];size=0
        while stack:
            p=stack.pop();size+=1
            for dx,dy,dz in offsets:
                n=(p[0]+dx,p[1]+dy,p[2]+dz)
                if n in remaining:
                    remaining.remove(n);stack.append(n)
        sizes.append(size)
    return sorted(sizes, reverse=True)


def alpha(volume):
    """Display opacity decreases with sampled-cell volume; no posterior or calibrated confidence."""
    return min(.48, .08 + .40 / (1. + volume / .12))


def display_alpha(volume, sufficient):
    # A tiny pair of mirror modes is still ambiguous, so cannot become an intense marker.
    a=alpha(volume)
    return a if sufficient else .06 + .30*(a-.06)


def abstain(reason, count=0):
    return dict(status=reason, constraint_count=count, indices=np.empty((0,3),int),
                region=np.empty((0,3)), metrics={})


def solve(observations, now=NOW, static_evidence=False, cell_bounds=False):
    if not np.isfinite(now) or not isinstance(observations,list) or not (1<=len(observations)<=16):
        return abstain('invalid-input')
    # One rejected row invalidates this aperture; no stale/mixed-frame accumulation.
    if any(not valid_observation(o, now) for o in observations):
        return abstain('invalid-observation')
    if len(observations)>1 and static_evidence is not True:
        return abstain('time-varying-source-or-unproved-static', len(observations))
    timestamps = [float(o['timestamp_ms']) for o in observations]
    if len(set(timestamps))!=len(timestamps):
        return abstain('duplicate-time', len(observations))
    pairs=np.asarray([o['pair'] for o in observations],float)
    qualities=np.asarray([o['confidence'] for o in observations],float)
    measured=np.asarray([o['delay_samples'] for o in observations],float)
    # Each synthetic measurement defines a hyperboloid band in *one fixed frame*.
    # Lower trusted confidence widens its bound. Retain all jointly satisfying cells.
    bands=.16/qualities
    residual=np.stack([delay(GRID,p)-v for p,v in zip(pairs,measured)],axis=1)
    normalized=residual/bands
    if cell_bounds:
        # Conservative *outer* bound for each cubic cell, not a joint feasibility proof.
        # For any point in its enclosing ball, ||∇(dL-dR)|| <= min(2,b/sqrt(rL*rR))
        # because b²=(rL-rR)² + rL*rR*||uL-uR||². Use minimum possible distances.
        radius=STEP*np.sqrt(3)/2
        slack=[]
        for pair in pairs:
            distances=np.maximum(np.linalg.norm(GRID[:,None,:]-pair[None,:,:],axis=-1)-radius,1e-12)
            derivative=np.minimum(2., BASELINE/np.sqrt(distances[:,0]*distances[:,1]))
            slack.append(derivative*radius*FS/C)
        keep=np.all(np.abs(residual)<=bands+np.stack(slack,axis=1)+1e-10,axis=1)
    else:
        keep=np.all(np.abs(normalized)<=1.+1e-10,axis=1)
    rank=geometry(pairs)
    if not keep.any():
        return {**abstain('empty-intersection',len(observations)), 'metrics':{'endpoint_rank':rank}}
    points, indices=GRID[keep],IDX[keep]
    sizes=components(indices)
    ratios=jacobian_ratio(points,pairs,qualities)
    ratio=float(np.min(ratios))
    volume=len(points)*STEP**3
    boundary=bool(np.any((indices==0)|(indices==(np.asarray(SHAPE)-1))))
    # Use every feasible component (not mean), refuse 3D localization claim for
    # planar / weak local geometry, multiple components or truncated bounds.
    sufficient=rank==3 and ratio>=.025 and len(sizes)==1 and not boundary
    status=('outer-bound-region-no-3d-claim' if cell_bounds else
            'bounded-3d-region' if sufficient else 'diagnostic-region-no-3d-claim')
    metrics={'endpoint_rank':rank,'minimum_local_jacobian_ratio':ratio,'sampled_cells':len(points),
             'sampled_volume_m3':volume,'component_sizes':sizes,'touches_grid_boundary':boundary,
             'extent_m':np.ptp(points,axis=0).tolist(),'alpha':display_alpha(volume,sufficient and not cell_bounds),
             'cell_bounds':cell_bounds,
             'weighted_rms_min':float(np.min(np.sqrt((normalized[keep]**2)@qualities/qualities.sum()))),
             'negative_z_cells':int(np.sum(points[:,2]<0)), 'positive_z_cells':int(np.sum(points[:,2]>0))}
    return dict(status=status,constraint_count=len(observations),indices=indices,region=points,metrics=metrics)


# Deterministic invented source positions and two microphone coordinates.
CENTRES=np.array([[-1.,-.8,-.6],[.9,-.7,.4],[.8,1.,-.5],[-.9,.8,.5],
                  [.4,-.2,-.7],[-.5,.2,.7],[.1,1.15,.1],[-.2,-1.,-.1]])
DIRECTIONS=np.array([[1.,.2,.5],[-.3,1.,-.4],[.4,-.2,1.],[.5,.7,.25],
                     [-.1,.6,.9],[.8,-.1,-.6],[-.6,.8,.5],[.3,.4,-.9]])


def fixture(mode, seed=0, moving=False, off_grid=False):
    rng=np.random.default_rng(seed)
    # Truth deliberately on a sampled cell; this measures construction coverage, not calibration.
    truth=np.array([rng.integers(-6,7),rng.integers(-6,7),rng.integers(3,8)])*STEP
    if off_grid: truth+=rng.uniform(-STEP*.45,STEP*.45,3)
    centres=CENTRES.copy();axes=DIRECTIONS.copy()
    if mode=='planar':
        centres[:,2]=0;axes[:,2]=0
    elif mode=='same':
        centres[:]=0;axes[:]=[1,0,0]
    elif mode!='nonplanar':
        raise ValueError(mode)
    observations=[]
    for i,(p,u) in enumerate(zip(centres,axes)):
        u=u/np.linalg.norm(u);pair=np.stack([p-u*BASELINE/2,p+u*BASELINE/2])
        source=truth+np.array([.23*i,-.17*i,.15*i]) if moving else truth
        measured=float(delay(source,pair)+rng.uniform(-.055,.055))
        # no physical impossible lag; bound noise is a known synthetic premise
        measured=float(np.clip(measured,-BASELINE*FS/C,BASELINE*FS/C))
        ts=NOW-100*(7-i)
        observations.append(dict(frame=FRAME,clock=CLOCK,calibration=CALIBRATION,track=TRACK,
            calibrated=True,associated=True,pair=pair.tolist(),timestamp_ms=ts,pose_timestamp_ms=ts,
            confidence=float(rng.uniform(.85,1.)),delay_samples=measured))
    return truth,observations


def covered(result, truth):
    return bool(len(result['region']) and np.any(np.linalg.norm(result['region']-truth,axis=1)<1e-8))


def summary():
    reports={}
    for mode in ('same','planar','nonplanar'):
        for n in (2,4,8):
            rows=[]
            for seed in range(24):
                truth,obs=fixture(mode,seed)
                result=solve(obs[:n],static_evidence=True)
                rows.append({**result['metrics'],'truth_cell_included':covered(result,truth),'status':result['status']})
            reports[f'{mode}-{n}']={
                'cases':len(rows), 'truth_cells_included':sum(r['truth_cell_included'] for r in rows),
                'median_cells':float(np.median([r['sampled_cells'] for r in rows])),
                'median_volume_m3':float(np.median([r['sampled_volume_m3'] for r in rows])),
                'median_alpha':float(np.median([r['alpha'] for r in rows])),
                'multi_component_cases':sum(len(r['component_sizes'])>1 for r in rows),
                '3d_region_cases':sum(r['status']=='bounded-3d-region' for r in rows),
                'both_z_signs_cases':sum(r['positive_z_cells']>0 and r['negative_z_cells']>0 for r in rows)}
    # Real sources are not grid-aligned. Compare nearest-cell retention under the
    # centre-only discretization against conservative possible-cell outer bounds.
    off=[]
    for seed in range(24):
        truth,obs=fixture('nonplanar',seed,off_grid=True)
        rc=solve(obs,static_evidence=True);rb=solve(obs,static_evidence=True,cell_bounds=True)
        parent=GRID[np.argmin(np.linalg.norm(GRID-truth,axis=1))]
        off.append((covered(rc,parent), covered(rb,parent),len(rc['region']),len(rb['region'])))
    reports['off-grid-nonplanar-8']={'cases':len(off), 'centre_nearest_cell_retained':sum(a[0] for a in off),
        'outer_bound_nearest_cell_retained':sum(a[1] for a in off),'centre_empty_cases':sum(a[2]==0 for a in off),
        'median_centre_cells':float(np.median([a[2] for a in off])),
        'median_outer_bound_cells':float(np.median([a[3] for a in off]))}
    moving_rows=[fixture('nonplanar',seed,moving=True)[1] for seed in range(24)]
    reports['moving-source']={'cases':24,
        'guarded_abstentions':sum(solve(o,static_evidence=False)['status']=='time-varying-source-or-unproved-static' for o in moving_rows),
        'blind_empty_intersections':sum(solve(o,static_evidence=True)['status']=='empty-intersection' for o in moving_rows)}
    return reports


def svg_example():
    """Render all occupied projected cells at one global alpha; overlapping Z never darkens XY."""
    w,h=915,510;size=210
    parts=[f'<svg xmlns="http://www.w3.org/2000/svg" width="{w}" height="{h}" viewBox="0 0 {w} {h}">',
           f'<rect width="100%" height="100%" fill="#f5f9fb"/>',
           '<g font-family="sans-serif" fill="#172e38"><text x="18" y="22" font-size="14">Synthetic TDOA feasible-region intersections (8 snapshots)</text>']
    for j,mode in enumerate(('same','planar','nonplanar','offgrid-outer')):
        outer=mode=='offgrid-outer'
        _,obs=fixture('nonplanar' if outer else mode,0,off_grid=outer)
        result=solve(obs,static_evidence=True,cell_bounds=outer);m=result['metrics'];pts=result['region'];x0=15+j*225
        parts.append(f'<text x="{x0+105}" y="42" text-anchor="middle" font-size="12">{mode}: {m["sampled_cells"]} cells</text>')
        parts.append(f'<text x="{x0+105}" y="56" text-anchor="middle" font-size="10">volume {m["sampled_volume_m3"]:.3f} m³ · alpha {m["alpha"]:.2f}</text>')
        for row,axis in enumerate((1,2)):
            y0=65+row*211;bound=3 if axis==1 else 2
            # Both vertical panels use the same world scale. Cropped display never moves with phone.
            unit=(size-12)/6; xmid=x0+size/2; ymid=y0+size/2
            parts.append(f'<rect x="{x0}" y="{y0}" width="{size}" height="{size-5}" rx="5" fill="none" stroke="#b6cad4"/>')
            parts.append(f'<line x1="{xmid}" y1="{ymid-bound*unit}" x2="{xmid}" y2="{ymid+bound*unit}" stroke="#c5d4da"/><line x1="{xmid-3*unit}" y1="{ymid}" x2="{xmid+3*unit}" y2="{ymid}" stroke="#c5d4da"/>')
            for px,py in np.unique(pts[:,[0,axis]],axis=0):
                x=xmid+px*unit; y=ymid-py*unit; cell=STEP*unit
                parts.append(f'<rect x="{x-cell/2:.3f}" y="{y-cell/2:.3f}" width="{cell:.3f}" height="{cell:.3f}" fill="#126b8f" opacity="{m["alpha"]:.4f}"/>')
            parts.append(f'<text x="{x0+4}" y="{y0+14}" font-size="10">X{"Y" if axis==1 else "Z"} projection</text>')
    parts.append('<text x="18" y="500" font-size="10">Pale = broader or ambiguous; planar mirror branches are never averaged. Outer = conservative possible cells, not calibrated probability.</text></g></svg>');return '\n'.join(parts)


class Tests(unittest.TestCase):
    def test_temporal_intersection(self):
        truth,obs=fixture('nonplanar',0)
        sets=[set(map(tuple,solve(obs[:n],static_evidence=True)['region'].tolist())) for n in (2,4,8)]
        self.assertTrue(sets[2] <= sets[1] <= sets[0]);self.assertIn(tuple(np.round(truth,5)),sets[2])
    def test_planar_reflection_preserved(self):
        truth,obs=fixture('planar',0);r=solve(obs,static_evidence=True)
        self.assertEqual(r['metrics']['endpoint_rank'],2);self.assertEqual(r['status'],'diagnostic-region-no-3d-claim')
        self.assertTrue(covered(r,truth));self.assertTrue(covered(r,truth*np.array([1,1,-1])))
        self.assertGreaterEqual(len(r['metrics']['component_sizes']),2)
    def test_same_pose_unobservable(self):
        truth,obs=fixture('same',0);r=solve(obs,static_evidence=True)
        self.assertEqual(r['metrics']['endpoint_rank'],1);self.assertEqual(r['status'],'diagnostic-region-no-3d-claim')
        self.assertTrue(covered(r,truth));self.assertGreater(r['metrics']['sampled_cells'],100)
    def test_nonplanar_concentrates(self):
        _,a=fixture('same',0);_,b=fixture('nonplanar',0)
        r0=solve(a,static_evidence=True);r1=solve(b,static_evidence=True)
        self.assertLess(r1['metrics']['sampled_cells'],r0['metrics']['sampled_cells'])
        self.assertGreater(r1['metrics']['alpha'],r0['metrics']['alpha']);self.assertEqual(r1['metrics']['endpoint_rank'],3)
    def test_reject_moving_source(self):
        _,obs=fixture('nonplanar',0,moving=True)
        self.assertEqual(solve(obs)['status'],'time-varying-source-or-unproved-static')
        self.assertEqual(solve(obs,static_evidence=True)['status'],'empty-intersection')
    def test_time_calibration_identity_guard(self):
        _,obs=fixture('nonplanar',0)
        for change in ({'timestamp_ms':-9000},{'pose_timestamp_ms':1234},{'clock':'wrong'},{'frame':'wrong'},
                       {'calibration':'wrong'},{'track':'wrong'},{'associated':False},{'calibrated':False},
                       {'confidence':.4},{'delay_samples':float('nan')},{'pair':[[0,0,0],[1,0,0]]}):
            bad=[dict(obs[0],**change),*obs[1:]]
            self.assertEqual(solve(bad,static_evidence=True)['status'],'invalid-observation')
    def test_duplicate_timestamp(self):
        _,obs=fixture('nonplanar',0);self.assertEqual(solve([obs[0],obs[0]],static_evidence=True)['status'],'duplicate-time')
    def test_alpha_monotone_and_bounded(self):
        self.assertGreater(alpha(.008), alpha(.8));self.assertLessEqual(alpha(0),.48)
        self.assertLess(display_alpha(.016,False),display_alpha(.016,True))
    def test_outer_bound_retains_offgrid_cell(self):
        for seed in range(8):
            truth,obs=fixture('nonplanar',seed,off_grid=True)
            r=solve(obs,static_evidence=True,cell_bounds=True)
            parent=GRID[np.argmin(np.linalg.norm(GRID-truth,axis=1))]
            self.assertTrue(covered(r,parent));self.assertEqual(r['status'],'outer-bound-region-no-3d-claim')
    def test_frame_fixed(self):
        _,obs=fixture('nonplanar',0);a=solve(obs,static_evidence=True)['region'];b=solve(list(reversed(obs)),static_evidence=True)['region']
        np.testing.assert_array_equal(a,b)


if __name__=='__main__':
    if sys.argv[1:]==['--test']:
        unittest.main(argv=[sys.argv[0]])
    elif sys.argv[1:]==['--run']:
        out=summary();Path('feasible_region_aggregate.json').write_text(json.dumps(out,indent=2)+'\n')
        Path('feasible_region_example.svg').write_text(svg_example()+'\n')
        print(json.dumps(out,indent=2))
    else: raise SystemExit(2)

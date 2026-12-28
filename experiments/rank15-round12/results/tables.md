## ko (M=451, N=1012, cross=837, mean_dur=254.19ms)
baseline Rank15: top1 0.69% (7) top5 1.48% (15) test 0.74/1.78 cross 0.12/0.84 storage 17.3KB
A: all 0.59%/2.77% (n 6/28) test 0.74/2.07 cross 0.12/2.03 storage 338.2KB cfg={'family': 'A', 'source': 'logmel', 'n_frames': 16, 'cmvn': True, 'trim': True, 'preemph': False, 'metric': 'l2'}
B: all 1.58%/2.77% (n 16/28) test 1.48/2.37 cross 0.12/0.24 storage 549.7KB cfg={'family': 'B', 'source': 'mfcc', 'n_frames': 24, 'cmvn': True, 'trim': False, 'preemph': True, 'delta': True, 'metric': 'cos'}
C: all 0.89%/2.27% (n 9/23) test 0.74/1.78 cross 0.12/1.08 storage 68.7KB cfg={'family': 'C', 'source': 'mfcc', 'split': 'dur25', 'content': 'mean', 'cmvn': True, 'metric': 'l2', 'trim': True, 'preemph': False, 'delta_src': True}
  VTLN B raw_min 1.38/2.96 rule minmax_min 0.4/3.36 dev_alpha 1.0 1.58/2.77 oracle 2.77/7.51 sum14 68.832ms/q rtf 0.270789
  VTLN A raw_min 0.69/3.06 rule raw_min 0.69/3.06 dev_alpha 1.0 0.59/2.77 oracle 1.19/3.66 sum14 30.382ms/q rtf 0.119524
## en_fleurs (M=266, N=420, cross=319, mean_dur=400.57ms)
baseline Rank15: top1 0.71% (3) top5 1.43% (6) test 0.76/1.89 cross 0.63/1.25 storage 10.6KB
A: all 0.95%/2.62% (n 4/11) test 0.76/2.27 cross 0.63/2.51 storage 199.5KB cfg={'family': 'A', 'source': 'logmel', 'n_frames': 16, 'cmvn': True, 'trim': False, 'preemph': False, 'metric': 'cos'}
B: all 0.95%/3.57% (n 4/15) test 1.14/3.41 cross 0.63/2.51 storage 216.1KB cfg={'family': 'B', 'source': 'mfcc', 'n_frames': 16, 'cmvn': True, 'trim': True, 'preemph': False, 'delta': True, 'metric': 'l2'}
C: all 0.95%/2.86% (n 4/12) test 0.76/1.89 cross 0.94/2.82 storage 62.3KB cfg={'family': 'C', 'source': 'logmel', 'split': 'dur25', 'content': 'mean_delta', 'cmvn': True, 'metric': 'l2', 'trim': True, 'preemph': False}
  VTLN B raw_min 0.48/2.38 rule avg_rank 0.71/2.62 dev_alpha 1.0 0.95/3.57 oracle 2.14/7.14 sum14 20.338ms/q rtf 0.050773
  VTLN A raw_min 0.95/2.38 rule minmax_min 1.43/2.86 dev_alpha 0.82 1.19/2.62 oracle 1.19/4.52 sum14 19.439ms/q rtf 0.048527
## en_hebrish (M=192, N=406, cross=0, mean_dur=175.81ms)
baseline Rank15: top1 2.22% (9) top5 5.42% (22) test 1.84/5.88 cross None/None storage 6.7KB
A: all 0.74%/5.17% (n 3/21) test 0.74/4.41 cross 0.0/0.0 storage 216.0KB cfg={'family': 'A', 'source': 'logmel', 'n_frames': 24, 'cmvn': True, 'trim': True, 'preemph': False, 'metric': 'l2'}
B: all 0.99%/4.68% (n 4/19) test 1.1/3.68 cross 0.0/0.0 storage 58.5KB cfg={'family': 'B', 'source': 'mfcc', 'n_frames': 12, 'cmvn': True, 'trim': True, 'preemph': True, 'delta': False, 'metric': 'cos'}
C: all 0.74%/4.43% (n 3/18) test 0.74/4.41 cross 0.0/0.0 storage 27.0KB cfg={'family': 'C', 'source': 'logmel', 'split': 'count3', 'content': 'mean', 'cmvn': False, 'metric': 'cos', 'trim': True, 'preemph': False}
  VTLN B raw_min 1.48/4.43 rule top5_vote_then_z 0.74/5.42 dev_alpha 1.06 0.99/4.43 oracle 4.43/14.53 sum14 8.621ms/q rtf 0.049033
  VTLN A raw_min 0.49/3.69 rule top5_vote_then_z 0.25/5.17 dev_alpha 1.06 0.74/5.17 oracle 1.23/6.16 sum14 30.918ms/q rtf 0.175857
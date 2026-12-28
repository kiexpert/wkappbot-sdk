import numpy as np
from evaluate import scores,cluster
truth=np.array([0,0,1,1])
a=scores(truth,np.array([2,2,1,1]))
assert a['correct_after_permutation']==4 and a['false_merge']==a['false_split']==0
b=scores(truth,np.array([1,1,1,1]))
assert b['false_merge']==4 and b['false_split']==0
c=scores(truth,np.arange(4))
assert c['false_merge']==0 and c['false_split']==2
x=np.array([[0,0],[0,1],[10,10],[10,11]],dtype=float)
pred=cluster(x,2)
assert scores(truth,pred)['correct_after_permutation']==4
print('4 aggregate clustering assertions PASS')

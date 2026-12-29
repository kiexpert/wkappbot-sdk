"""Exact incremental threshold-coverage optimization with unchanged tie scores."""
import numpy as np
def _prepare(D,k,threshold,initial):
 D=np.asarray(D)
 if D.ndim!=2 or D.shape[0]!=D.shape[1] or len(D)==0 or np.any(D<0) or not np.issubdtype(D.dtype,np.integer):raise ValueError('expected nonempty square nonnegative integer distance matrix')
 if not 0<k<=len(D) or threshold<0:raise ValueError('invalid budget or threshold')
 initial=max(int(D.max()),threshold)+1 if initial is None else int(initial)
 if initial<=threshold or initial<=int(D.max()):raise ValueError('initial nearest must exceed all distances and threshold')
 return D,np.full(len(D),initial,dtype=np.int64),np.ones(len(D),bool)
def exact_reference(D,k,threshold,initial=None):
 D,nearest,remaining=_prepare(D,k,threshold,initial);med=[]
 for _ in range(k):
  new=(D<=threshold)&(nearest[None,:]>threshold);gain=new.sum(axis=1,dtype=np.int64);gain[~remaining]=-1
  top=np.flatnonzero(gain==gain.max())
  if gain[top[0]]>0:
   err=(D[top]*new[top]).sum(axis=1,dtype=np.int64);top=top[err==err.min()]
  improve=np.maximum(nearest[None,:]-D[top],0).sum(axis=1,dtype=np.int64)
  q=int(top[np.argmax(improve)]);med.append(q);remaining[q]=False;nearest=np.minimum(nearest,D[q])
 return np.asarray(med),nearest
def exact_incremental(D,k,threshold,initial=None):
 D,nearest,remaining=_prepare(D,k,threshold,initial);adj=D<=threshold;gain=adj.sum(axis=1,dtype=np.int64);med=[]
 for _ in range(k):
  gain[~remaining]=-1;top=np.flatnonzero(gain==gain.max())
  if gain[top[0]]>0:
   new=adj[top]&(nearest[None,:]>threshold);err=(D[top]*new).sum(axis=1,dtype=np.int64);top=top[err==err.min()]
  improve=np.maximum(nearest[None,:]-D[top],0).sum(axis=1,dtype=np.int64)
  q=int(top[np.argmax(improve)]);med.append(q);remaining[q]=False
  newly=adj[q]&(nearest>threshold)
  if np.any(newly):gain-=adj[:,newly].sum(axis=1,dtype=np.int64)
  nearest=np.minimum(nearest,D[q])
 return np.asarray(med),nearest

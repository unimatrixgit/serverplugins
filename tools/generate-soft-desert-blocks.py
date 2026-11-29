"""Reproducible material finish for vanilla block UVs; preserves alpha, poses and custom spice."""
from pathlib import Path
import hashlib,json,sys,io
import numpy as np
from PIL import Image,ImageFilter,ImageDraw
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'tools'))
from plugin_vanilla_art import PROTECTED
SOURCE=ROOT/'network/resource-pack/vanilla-art/overlay'
OUTPUT=ROOT/'network/resource-pack/desert-blocks'
def finish(data,name):
 im=Image.open(io.BytesIO(data)).convert('RGBA');alpha=im.getchannel('A');a=np.array(im,dtype=float);rgb=a[:,:,:3]
 # Preserve semantic colours and small UV details; soften material contrast rather than blur silhouettes.
 if name in ('stone','sandstone','red_sandstone') and im.width==im.height:
  y,x=np.mgrid[0:im.height,0:im.width];phase=2*np.pi
  relief=.022*np.cos(phase*(y/im.height*3+.08*np.sin(phase*x/im.width)))+.018*np.sin(phase*x/im.width*2)*np.cos(phase*y/im.height)
  base=np.array((135,133,121) if name=='stone' else (198,174,125) if name=='sandstone' else (181,132,94))
  rgb=base[None,None,:]*(1+relief[...,None])
 luminance=rgb@np.array([.2126,.7152,.0722]);neutral=np.stack([luminance*1.065+8,luminance*1.015+6,luminance*.91+5],axis=-1)
 saturation=rgb.max(axis=-1)-rgb.min(axis=-1);weight=np.where(saturation<35,.60,.18)[...,None]
 rgb=rgb*(1-weight)+neutral*weight
 mean=np.mean(rgb,axis=(0,1));rgb=mean+(rgb-mean)*.76
 out=Image.fromarray(np.clip(rgb,0,255).astype('uint8'),'RGB').convert('RGBA');out.putalpha(alpha);return out
if __name__=='__main__':
 entries=[]
 for p in sorted((SOURCE/'assets/minecraft/textures/block').glob('*.png')):
  key=p.relative_to(SOURCE).as_posix()
  if key in PROTECTED:continue
  data=p.read_bytes();image=finish(data,p.stem);target=OUTPUT/'overlay'/key;target.parent.mkdir(parents=True,exist_ok=True);image.save(target,compress_level=9)
  entries.append({'path':key,'beforeSha256':hashlib.sha256(data).hexdigest(),'sha256':hashlib.sha256(target.read_bytes()).hexdigest()})
 (OUTPUT/'inputs.json').write_text(json.dumps({'style':'soft desert material finish; original block UV silhouettes and semantic colours retained','entries':entries},indent=2)+'\n',encoding='utf-8')
 print('Generated block texture surfaces:',len(entries))

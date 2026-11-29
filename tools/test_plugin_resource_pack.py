import json
from pathlib import Path
import sys
import tempfile
import hashlib
import unittest
sys.path.insert(0,str(Path(__file__).resolve().parent))
import plugin_resource_pack as pack

PNG=b'\x89PNG\r\n\x1a\n'+b'\0'*16
class DependencyTests(unittest.TestCase):
 def test_item_display_entity_model_requires_an_explicit_item_atlas_sprite(self):
  files={'assets/test/items/entity/animal.json':pack.encoded({'model':{'type':'minecraft:model','model':'test:entity/animal'}}),
   'assets/test/models/entity/animal.json':pack.encoded({'textures':{'fur':'test:entity/animal','particle':'#fur'}}),
   'assets/test/textures/entity/animal.png':PNG}
  self.assertEqual(pack.required_item_sprites(files,{}),{'test:entity/animal'})
  with self.assertRaisesRegex(ValueError,'Item atlas missing'):pack.validate_item_atlas(files,{})
  files['assets/minecraft/atlases/items.json']=pack.encoded({'sources':[{'type':'minecraft:single','resource':'test:entity/animal','sprite':'test:entity/animal'}]})
  pack.validate_item_atlas(files,{})
 def test_historical_missing_default_font_is_rejected(self):
  files={'assets/minecraft/font/default.json':pack.encoded({'providers':[{'type':'reference','id':'dunerealms:imperial_menus'}]})}
  with self.assertRaisesRegex(ValueError,'Missing font'):pack.Closure(files,{}).validate()
 def test_font_cycles_and_missing_bitmap_fail(self):
  key='assets/test/font/a.json'
  for provider in ({'type':'reference','id':'test:a'},{'type':'bitmap','file':'test:absent.png'}):
   with self.assertRaises(ValueError):pack.Closure({key:pack.encoded({'providers':[provider]})},{}).validate()
 def test_parent_cycles_and_missing_texture_fail(self):
  key='assets/test/models/a.json'
  for obj in ({'parent':'test:a'},{'textures':{'layer0':'test:absent'}}):
   with self.assertRaises(ValueError):pack.Closure({key:pack.encoded(obj)},{}).validate()
 def test_inherited_face_variables_resolve_in_child_context(self):
  parent={'elements':[{'faces':{'north':{'texture':'#all'}}}]}
  files={'assets/test/models/child.json':pack.encoded({'parent':'test:parent','textures':{'all':'test:real'}}),'assets/test/textures/real.png':PNG}
  self.assertEqual(pack.Closure(files,{'assets/test/models/parent.json':pack.encoded(parent)}).validate()['models'],1)
 def test_duplicate_atlas_sprite_and_dangling_item_target_fail(self):
  source={'type':'minecraft:single','resource':'test:real'}
  with self.assertRaisesRegex(ValueError,'Duplicate atlas'):pack.Closure({'assets/minecraft/atlases/items.json':pack.encoded({'sources':[source,source]}),'assets/test/textures/real.png':PNG},{}).validate()
  with self.assertRaisesRegex(ValueError,'Missing model'):pack.Closure({'assets/test/items/a.json':pack.encoded({'model':{'type':'minecraft:model','model':'test:absent'}})},{}).validate()

class CompletePackTests(unittest.TestCase):
 @classmethod
 def setUpClass(cls):
  import os
  cls.vanilla=pack.client_assets(pack.ROOT/'build/resourcepack-cache',os.environ.get('DUNE_PACK_CLIENT'))
 def test_actual_complete_pack_closure_and_all224_equipment_keys(self):
  with tempfile.TemporaryDirectory() as tmp:
   out=Path(tmp)/('DuneRealms-Resources-'+'a'*40+'.zip');result=pack.build(out,'a'*40,self.vanilla);files=pack.read_zip(out)
   self.assertTrue(result['unified']);self.assertEqual(result['delivery'],'server')
   owner=pack.ROOT/'network/resource-pack/owner-items'
   if (owner/'baseline-02e.json').is_file():
    baseline=json.loads((owner/'baseline-02e.json').read_text(encoding='utf-8'))['entries']
    changes={r['path']:r['sha256'] for r in json.loads((owner/'inputs.json').read_text(encoding='utf-8'))['entries']}
    self.assertEqual(len(changes),654)
    blocks=pack.ROOT/'network/resource-pack/desert-blocks/inputs.json'
    if blocks.is_file():
     additions=json.loads(blocks.read_text(encoding='utf-8'))['entries'];self.assertEqual(len(additions),1293)
     changes.update({r['path']:r['sha256'] for r in additions})
     import plugin_vanilla_art as block_art
     for row in additions:
      key=row['path'];before=(pack.ROOT/'network/resource-pack/vanilla-art/overlay'/key).read_bytes()
      w,h,rgba=block_art.decode_png(files[key]);bw,bh,original=block_art.decode_png(before)
      self.assertEqual((w,h),(bw,bh),key);self.assertEqual(rgba[3::4],original[3::4],key)
     self.assertFalse(set(changes)&block_art.PROTECTED)

    self.assertEqual(set(files),set(baseline))
    for key,expected in baseline.items():
     if key!='pack.mcmeta':self.assertEqual(hashlib.sha256(files[key]).hexdigest(),changes.get(key,expected),key)

   self.assertEqual(len([n for n in files if n.startswith('assets/dunerealms/items/equipment/')]),224)
   for key in ['ecology/jerboa_cooked_meat','equipment/uncommon_mk3_helmet','equipment/uncommon_mk3_chestplate','equipment/uncommon_mk3_leggings','equipment/uncommon_mk3_boots','currency/coin_001','spy_module']:
    self.assertIn('assets/dunerealms/items/'+key+'.json',files)
   self.assertIn('assets/dunerealms/font/card_art.json',files)
   self.assertEqual(result['vanillaArtwork']['textures'],2289)
   self.assertEqual(result['vanillaArtwork']['itemCatalog']['definitions'],1658)
   self.assertEqual(result['vanillaArtwork']['itemCatalog']['modelReferences'],2344)
   self.assertEqual(result['vanillaArtwork']['itemCatalog']['nativeGeneratedTrimSprites'],64)
   meta=json.loads(files['pack.mcmeta'])
   original_meta=json.loads(pack.read_zip(pack.ROOT/'network/resource-pack/mcgui/transport-0.8.6.zip')['pack.mcmeta'])
   self.assertEqual(meta['overlays'],original_meta['overlays'])
   import plugin_vanilla_art as art
   for key in art.PROTECTED:self.assertEqual(files[key],(pack.SOURCE/'overlay'/key).read_bytes())
   expected_custom={}
   for directory in (pack.SOURCE/'legacy',pack.ROOT/'network/resource-pack/shared',pack.SOURCE/'overlay'):
    for path in directory.rglob('*'):
     if path.is_file() and path.relative_to(directory).as_posix().startswith('assets/dunerealms/'):
      expected_custom[path.relative_to(directory).as_posix()]=path.read_bytes()
   for key,payload in expected_custom.items():self.assertTrue(files.get(key)==payload,key)
   self.assertNotIn('assets/minecraft/font/default.json',files)
   sprites={source['sprite'] for source in json.loads(files['assets/minecraft/atlases/items.json'])['sources']}
   self.assertIn('dunerealms:entity/jerboa',sprites)
   self.assertIn('assets/dunerealms/items/entity/tiny_worm.json',files)
   pack.validate_item_atlas(files,self.vanilla)
   transport=pack.read_zip(pack.ROOT/'network/resource-pack/mcgui/transport-0.8.6.zip')
   for name,payload in transport.items():
    if name!='pack.mcmeta':self.assertEqual(files[name],payload)
   self.assertGreater(result['validation']['models'],300)
   first=out.read_bytes();pack.build(out,'a'*40,self.vanilla);self.assertEqual(first,out.read_bytes())
   import plugin_menu_pack as contract
   self.assertTrue(contract.load_menu(Path(tmp),'a'*40)[1]['unified'])
   configs=contract.config_payloads(result);self.assertIn('delivery: server',configs['DunerealmsGUI/menu-pack.yml']);self.assertIn(result['packId'],configs['DunerealmsGUI/menu-pack.yml'])

if __name__=='__main__':unittest.main()

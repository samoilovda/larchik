"""Makes the archives the app is tested on. Usage: fixtures.py DIR

RAR and LZH cannot be made with free tools, so those come from the tests of libarchive: DIR/rar, checked by rar.sha256.
"""
import binascii, hashlib, io, os, subprocess, sys, tarfile, zipfile
from pathlib import Path
D = sys.argv[1]; os.makedirs(D, exist_ok=True)
REAL = ['Договор аренды.docx','Приложение 1.pdf','Акт сверки за ноябрь.xlsx','Фотографии с отпуска/Море и горы.jpg','Фотографии с отпуска/Вечерний город.jpg','Письмо заказчику.txt','Список участников.csv','План работ на январь.txt']
SHORT = ['Документы/Отчёт за год.txt','Документы/Счёт №5.txt','Фото/Лето.txt']
def mkzip(name, enc, names):
    # zipfile writes no old encodings, and its insides differ between versions: plain names of the same length are replaced in the bytes.
    raw = [n.encode(enc) for n in names]; plain = [b'@%02d' % i + b'@' * (len(r) - 3) for i, r in enumerate(raw)]
    with zipfile.ZipFile(f'{D}/{name}', 'w', zipfile.ZIP_DEFLATED) as z:
        for n, p in zip(names, plain):
            i = zipfile.ZipInfo(p.decode()); i.create_system = 0; i.compress_type = 8; z.writestr(i, n * 20)
    data = Path(f'{D}/{name}').read_bytes()
    for r, p in zip(raw, plain): assert data.count(p) == 2; data = data.replace(p, r)
    Path(f'{D}/{name}').write_bytes(data)
mkzip('real1251.zip','cp1251',REAL); mkzip('real866.zip','cp866',REAL)
mkzip('short1251.zip','cp1251',SHORT); mkzip('short866.zip','cp866',[n.replace('№','N') for n in SHORT])
mkzip('one1251.zip','cp1251',['Лето.txt']); mkzip('one866.zip','cp866',['Лето.txt'])
mkzip('caps1251.zip','cp1251',['ПРИКАЗ.TXT','СМЕТА.TXT']); mkzip('caps866.zip','cp866',['ПРИКАЗ.TXT','СМЕТА.TXT'])
mkzip('noflag-utf8.zip','utf-8',REAL)
mkzip('german850.zip','cp850',['Müller Übersicht.txt','Größe.txt'])
mkzip('sjis.zip','cp932',['新しいフォルダー/写真.jpg','ソース一覧表.txt','能力.txt','テスト.txt'])
mkzip('gbk.zip','gbk',['新建文件夹/照片1.jpg','图片.jpg','使用说明.txt'])
mkzip('big5.zip','cp950',['新增資料夾/圖片.jpg','使用說明.txt','功能許可.txt'])
mkzip('korean.zip','cp949',['새 폴더/사진.jpg','사용설명서.txt'])
with zipfile.ZipFile(f'{D}/utf8.zip','w') as z: z.writestr('Привет мир.txt','ok')
with zipfile.ZipFile(f'{D}/slip.zip','w') as z: z.writestr('ok.txt','ok'); z.writestr('../../evil-slip.txt','evil')
def mktar(name, items, **kw):
    with tarfile.open(f'{D}/{name}','w',**kw) as t:
        for n,k,v in items:
            i = tarfile.TarInfo(n)
            if k == 'l': i.type = tarfile.SYMTYPE; i.linkname = v; t.addfile(i)
            else: i.size = len(v); t.addfile(i, io.BytesIO(v))
mktar('link.tar',[('ok.txt','f',b'ok'),('up','l','../..'),('up/escaped.txt','f',b'evil')])
mktar('over.tar',[('ok.txt','f',b'ok'),('v','l','../../victim.txt'),('v','f',b'evil')])
mktar('tar1251.tar',[(n,'f',b'x') for n in REAL],format=tarfile.GNU_FORMAT,encoding='cp1251')
# Cut off before its list of files.
whole = Path(f'{D}/real1251.zip').read_bytes(); Path(f'{D}/broken.zip').write_bytes(whole[:900])

LIBARCHIVE = 'https://raw.githubusercontent.com/libarchive/libarchive/2d3a853910193791ca11e71784542603e17f4924/libarchive/test/'
os.makedirs(f'{D}/rar', exist_ok=True)
for line in Path(__file__).with_name('rar.sha256').read_text().splitlines():
    digest, name = line.split(); target = Path(f'{D}/rar/{name}')
    if not target.exists():
        text = subprocess.run(['curl', '-fsSL', LIBARCHIVE + name + '.uu'], capture_output=True, check=True).stdout.splitlines()
        data = b''.join(binascii.a2b_uu(l) for l in text[1:text.index(b'end')])
        target.write_bytes(data)
    assert hashlib.sha256(target.read_bytes()).hexdigest() == digest, name

"""合并 Chrome 的矢量打印页，给中文页面增加书签。"""
from pathlib import Path
from pypdf import PdfReader, PdfWriter
import sys

tmp = Path(sys.argv[1])
out = Path(__file__).resolve().parents[1]
titles = sys.argv[2:]
for filename, indexes in (('Keel-架构图谱', range(4)),('Keel-完整拼图', [4])):
    writer = PdfWriter()
    for index in indexes:
        doc = PdfReader(tmp / f'{index}.pdf')
        if len(doc.pages) != 1:
            raise ValueError(f'{index} 跨页，实际共 {len(doc.pages)} 页')
        page = writer.add_page(doc.pages[0])
        writer.add_outline_item(titles[index], len(writer.pages)-1)
        print(titles[index], '  ', str(page.mediabox), '  ', len(page.extract_text()), '字')
    writer.add_metadata({'/Title':filename.replace('-', ' · '), '/Subject': '共享的智能体运行基座', '/Author':'Keel'})
    writer.compress_identical_objects()
    with open(out/(filename+'.pdf'),'wb') as fh:
        writer.write(fh)

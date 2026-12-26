import re, sys
from collections import OrderedDict

src, out_m3u, out_txt = sys.argv[1], sys.argv[2], sys.argv[3]
bad = ('127.0.0.1', 'localhost', ':1905', '/proxy/', '0.0.0.0')
entries, pending, options = [], None, []
for line in open(src, encoding='utf-8', errors='ignore'):
    line = line.strip()
    if line.startswith('#EXTINF'):
        pending, options = line, []
    elif line.startswith(('#EXTVLCOPT', '#KODIPROP')) and pending:
        # 保留 UA / Referer 等请求头选项，丢了这类频道在播放器里会直接被上游拒
        options.append(line)
    elif line and not line.startswith('#') and pending:
        if not any(b in line for b in bad):
            entries.append((pending, options, line))
        pending, options = None, []

# 抓取异常时宁可让本轮失败，也不要把仓库里上一份可用清单覆盖成空的
if len(entries) < 10:
    print(f'only {len(entries)} direct channels kept, aborting to keep previous playlist')
    sys.exit(1)

with open(out_m3u, 'w', encoding='utf-8') as f:
    f.write('#EXTM3U\n')
    for inf, opts, url in entries:
        f.write(inf + '\n')
        for opt in opts:
            f.write(opt + '\n')
        f.write(url + '\n')

groups = OrderedDict()
for inf, opts, url in entries:
    m = re.search(r'group-title="([^"]*)"', inf)
    groups.setdefault(m.group(1) if m else '未分组', []).append(
        (inf.rsplit(',', 1)[-1].strip(), url))
with open(out_txt, 'w', encoding='utf-8') as f:
    for g, items in groups.items():
        f.write(f'{g},#genre#\n')
        for name, url in items:
            f.write(f'{name},{url}\n')
print(f'kept {len(entries)} direct channels')

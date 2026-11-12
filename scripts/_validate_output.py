import json, glob, os, sys
from jsonschema import Draft7Validator

repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# 可选第 1 个参数：输出根目录（默认 runs）。支持 `python scripts/_validate_output.py runs/gate`
root = sys.argv[1] if len(sys.argv) > 1 else os.path.join(repo, 'runs')
if not os.path.isabs(root):
    root = os.path.join(repo, root)
schema = json.load(open(os.path.join(repo, 'docs/spec/output-spec.schema.json')))
v = Draft7Validator(schema, format_checker=Draft7Validator.FORMAT_CHECKER)
ok = True
files = sorted(glob.glob(os.path.join(root, '*', 'output.json')))
if not files:
    print('NO OUTPUT FOUND under', root)
    sys.exit(1)
for f in files:
    data = json.load(open(f))
    errs = sorted(v.iter_errors(data), key=lambda e: list(e.path))
    tag = os.path.dirname(f).split(os.sep)[-1]
    if errs:
        ok = False
        print('FAIL', tag)
        for e in errs[:5]:
            print('   ', list(e.path), e.message[:90])
    else:
        print('PASS', tag)
print()
print('ALL PASS (%d runs)' % len(files) if ok else 'SOME FAILED')
sys.exit(0 if ok else 1)

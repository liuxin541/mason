import json, glob, os, sys
from jsonschema import Draft7Validator

repo = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
schema = json.load(open(os.path.join(repo, 'docs/spec/output-spec.schema.json')))
v = Draft7Validator(schema, format_checker=Draft7Validator.FORMAT_CHECKER)
ok = True
for f in sorted(glob.glob(os.path.join(repo, 'runs', '*', 'output.json'))):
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
print('ALL PASS' if ok else 'SOME FAILED')
sys.exit(0 if ok else 1)

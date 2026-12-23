"""실행된 테스트 수를 세고, 0건이거나 건너뛴 테스트가 있으면 실패한다."""
import pathlib
import sys
import xml.etree.ElementTree as ET

reports = sorted(pathlib.Path("backend").glob("**/build/test-results/test/TEST-*.xml"))
total = skipped = 0
for report in reports:
    suite = ET.parse(report).getroot()
    total += int(suite.get("tests", 0))
    skipped += int(suite.get("skipped", 0))
    print(f"{suite.get('name')}: tests={suite.get('tests')} skipped={suite.get('skipped')}")
print(f"합계: 실행 {total - skipped}, 건너뜀 {skipped}")
if total == 0 or skipped:
    sys.exit("테스트가 없거나 건너뛴 테스트가 있습니다")

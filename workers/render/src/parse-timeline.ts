import {readFileSync} from 'node:fs';
import {Ajv2020} from 'ajv/dist/2020.js';
import {validateTimeline, type CaptionTimeline} from './timeline.ts';

const schema = JSON.parse(
  readFileSync(new URL('../../../contracts/timeline.schema.json', import.meta.url), 'utf8'),
);
const matchesSchema = new Ajv2020().compile<CaptionTimeline>(schema);

/** 외부 입력의 형식을 계약 스키마로 검사한 뒤 시간과 NFC 규칙을 검사한다. */
export function parseTimeline(input: unknown): CaptionTimeline {
  if (!matchesSchema(input)) {
    const [error] = matchesSchema.errors ?? [];
    throw new Error(`Timeline does not match the schema: ${error?.instancePath || '/'} ${error?.message}`);
  }
  validateTimeline(input);
  return input;
}

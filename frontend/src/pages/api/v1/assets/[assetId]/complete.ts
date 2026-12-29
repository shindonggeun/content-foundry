import { relay } from '@/server/relay';

// Next 가 빌드할 때 읽으므로 파일마다 그대로 적는다
export const config = { api: { bodyParser: false, externalResolver: true, responseLimit: false } };

export default relay('complete');

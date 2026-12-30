import { ContentWriteGuard } from '@/components/content-archive';
import { Suspense } from 'react';
import { RevisionEditor } from '@/contents/revision-editor';

export default function EditPage() {
  return <Suspense><ContentWriteGuard edit><RevisionEditor /></ContentWriteGuard></Suspense>;
}

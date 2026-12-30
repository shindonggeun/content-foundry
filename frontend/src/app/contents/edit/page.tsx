import { Suspense } from 'react';
import { RevisionEditor } from '@/contents/revision-editor';

export default function EditPage() {
  return <Suspense><RevisionEditor /></Suspense>;
}

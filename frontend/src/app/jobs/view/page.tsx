import { Suspense } from 'react';
import { JobDetail } from '@/components/job-detail';

export default function JobPage() {
  return <Suspense><JobDetail /></Suspense>;
}

import { Suspense } from 'react';
import { JobList } from '@/components/job-list';

export default function ChannelJobsPage() {
  return <Suspense><JobList /></Suspense>;
}

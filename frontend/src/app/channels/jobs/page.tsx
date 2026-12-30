import { ChannelWriteGuard } from '@/components/content-archive';
import { Suspense } from 'react';
import { JobList } from '@/components/job-list';

export default function ChannelJobsPage() {
  return <Suspense><ChannelWriteGuard><JobList /></ChannelWriteGuard></Suspense>;
}

import Link from 'next/link';
import { button, heading } from '@/components/styles';

export default function NotFound() {
  return (
    <>
      <h1 className={heading}>없는 화면입니다</h1>
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

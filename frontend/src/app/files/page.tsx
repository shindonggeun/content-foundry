import { ImportForm } from '@/components/import-form';
import { ImportList } from '@/components/import-list';
import { heading } from '@/components/styles';

export default function FilesPage() {
  return (
    <>
      <h1 className={heading}>파일 가져오기</h1>
      <ImportForm />
      <ImportList />
    </>
  );
}

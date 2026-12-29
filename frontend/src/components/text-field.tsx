import { useId, type ComponentProps } from 'react';
import { input } from './styles';

type Props = Omit<ComponentProps<'input'>, 'id' | 'className'> & { label: string; hint?: string; errors?: string[] };

export function TextField({ label, hint, errors = [], ...props }: Props) {
  const id = useId();
  const invalid = errors.length > 0;
  return (
    <div className="flex flex-col gap-1">
      <label htmlFor={id} className="font-medium">
        {label}
      </label>
      <input
        id={id}
        className={input}
        aria-invalid={invalid}
        aria-describedby={`${id}-hint ${id}-errors`}
        autoCapitalize="none"
        autoCorrect="off"
        spellCheck={false}
        {...props}
      />
      <p id={`${id}-hint`} className="text-sm text-muted empty:hidden">
        {hint}
      </p>
      <p id={`${id}-errors`} className="text-sm break-words text-danger empty:hidden">
        {errors.join(' ')}
      </p>
    </div>
  );
}

import { forwardRef, type SVGProps } from 'react';
import { cn } from '@/lib/utils';

/**
 * The icon of an "add" button: a filled disc with the plus cut out of it. It takes the button's text colour, so on a
 * primary button the disc is white and the plus shows the button's own colour through it.
 */
export const AddIcon = forwardRef<SVGSVGElement, SVGProps<SVGSVGElement>>(({ className, ...props }, ref) => (
  <svg ref={ref} viewBox="0 0 24 24" fill="currentColor" aria-hidden="true" className={cn('h-4 w-4 shrink-0', className)} {...props}>
    <path fillRule="evenodd" clipRule="evenodd"
      d="M12 1a11 11 0 1 0 0 22 11 11 0 0 0 0-22Zm-1.5 5.5h3v4h4v3h-4v4h-3v-4h-4v-3h4v-4Z" />
  </svg>
));
AddIcon.displayName = 'AddIcon';

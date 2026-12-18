import {Component, effect, inject, signal, WritableSignal} from '@angular/core';
import {BookService} from '../../../../services/book.service';
import {BookModel} from '../../../../models/book.model';
import {FormsModule} from '@angular/forms';
import {log} from '@angular-devkit/build-angular/src/builders/ssr-dev-server';

@Component({
  selector: 'app-book-index',
  imports: [
    FormsModule
  ],
  templateUrl: './book-index.component.html',
  styleUrl: './book-index.component.scss'
})
export class BookIndexComponent {
  private readonly _bookService: BookService = inject(BookService);

  books: BookModel[] = [];
  recipeUrl: WritableSignal<string> = signal("");

  constructor() {
    this._bookService.getBooks().subscribe(books => {
      this.books = books;
    })
    effect(() => {
      console.log(this.recipeUrl())
    })
  }

  extractRecipe() {
    if (!this.recipeUrl()) {
      return;
    }
    this._bookService.getRecipe(this.recipeUrl()).subscribe(recipe => {
      console.log(recipe);
      alert(recipe);
    });
  }
}

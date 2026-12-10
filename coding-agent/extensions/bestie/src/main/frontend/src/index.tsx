import { mountRoot } from './mountRoot';
import { BrowserRouter } from 'react-router';
import { BestieApp } from './BestieApp';
import '@shared/index.css';
import './style.css';
mountRoot(<BrowserRouter><BestieApp /></BrowserRouter>);

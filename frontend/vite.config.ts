import {defineConfig, loadEnv} from 'vite';
import react from '@vitejs/plugin-react-swc';
import * as path from 'path';

// API Gateway IDs of retired backends. A production build pointing at one of
// these would deploy a site whose newer routes all return 404.
const RETIRED_API_IDS = ['vfp81t4bjf'];

export default defineConfig(({mode}) => {
    const apiBaseUrl = loadEnv(mode, process.cwd(), 'VITE_').VITE_API_BASE_URL ?? '';
    if (mode === 'production') {
        const retired = RETIRED_API_IDS.find((id) => apiBaseUrl.includes(id));
        if (retired) {
            throw new Error(`VITE_API_BASE_URL points at the retired API ${retired} (${apiBaseUrl}). `
                + 'Update the build variable (e.g. Cloudflare Workers Builds) or remove it to use .env.production.');
        }
        console.log(`[valstats] Building against API: ${apiBaseUrl || '(relative /api/valorant)'}`);
    }

    return {
        plugins: [react()],
        resolve: {
            extensions: ['.js', '.jsx', '.ts', '.tsx', '.json'],
            alias: {
                'vaul@1.1.2': 'vaul',
                'sonner@2.0.3': 'sonner',
                'recharts@2.15.2': 'recharts',
                'react-resizable-panels@2.1.7': 'react-resizable-panels',
                'react-hook-form@7.55.0': 'react-hook-form',
                'react-day-picker@8.10.1': 'react-day-picker',
                'next-themes@0.4.6': 'next-themes',
                'lucide-react@0.487.0': 'lucide-react',
                'input-otp@1.4.2': 'input-otp',
                'embla-carousel-react@8.6.0': 'embla-carousel-react',
                'cmdk@1.1.1': 'cmdk',
                'class-variance-authority@0.7.1': 'class-variance-authority',
                '@radix-ui/react-select@2.1.6': '@radix-ui/react-select',
                '@radix-ui/react-collapsible@1.1.3': '@radix-ui/react-collapsible',
                '@': path.resolve(__dirname, './src'),
            },
        },
        build: {
            target: 'esnext',
            outDir: 'build',
        },
        server: {
            port: 3000,
            open: true,
            proxy: {
                '/api': {
                    target: 'http://localhost:8080',
                    changeOrigin: true,
                },
            },
        },
    };
});

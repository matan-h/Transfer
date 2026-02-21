document.addEventListener('DOMContentLoaded', () => {
    const dropZone = document.getElementById('drop-zone');
    const fileInput = document.getElementById('file-input');
    const filesTableBody = document.querySelector('#files-table tbody');
    const uploadProgressContainer = document.getElementById('upload-progress-container');
    const noFilesMessage = document.getElementById('no-files-message');
    const themeToggleButton = document.getElementById('theme-toggle');
    const themeIcon = document.getElementById('theme-icon');
    const pasteButton = document.getElementById('paste-button');
    const downloadAllZipButton = document.getElementById('download-all-zip-button');

    const selectAllCheckbox = document.getElementById('select-all-checkbox');
    const breadcrumbsContainer = document.getElementById('breadcrumbs-container');
    const selectFilesBtn = document.getElementById('select-files-btn');
    const selectFolderBtn = document.getElementById('select-folder-btn');
    const folderInput = document.getElementById('folder-input');
    const viewToggleButton = document.getElementById('view-toggle-button');
    const tableContainer = document.querySelector('.table-container');



    // Modal elements
    const confirmationModalOverlay = document.getElementById('confirmation-modal-overlay');
    const confirmationModalMessage = document.getElementById('confirmation-modal-message');
    const modalConfirmButton = document.getElementById('modal-confirm-button');
    const modalCancelButton = document.getElementById('modal-cancel-button');
    const doNotAskAgainCheckbox = document.getElementById('do-not-ask-again');

    const renameModalOverlay = document.getElementById('rename-modal-overlay');
    const renameInput = document.getElementById('rename-input');
    const modalRenameConfirmButton = document.getElementById('modal-rename-confirm-button');
    const modalRenameCancelButton = document.getElementById('modal-rename-cancel-button');

    const mediaGalleryOverlay = document.getElementById('media-gallery-overlay');
    const mediaGalleryContent = document.getElementById('media-gallery-content');
    const galleryDownloadButton = document.getElementById('gallery-download-button');
    const galleryCloseButton = document.getElementById('gallery-close-button');

    const searchInput = document.getElementById('search-input');
    const connectedBadge = document.getElementById('connected-badge');
    const connectedCount = document.getElementById('connected-count');
    const activityLogContainer = document.getElementById('activity-log');

    // Batch Bar elements
    const batchActionBar = document.getElementById('batch-action-bar');
    const batchCount = document.getElementById('batch-count');
    const batchDownloadButton = document.getElementById('batch-download-button');
    const batchDeleteButton = document.getElementById('batch-delete-button');
    const batchClearButton = document.getElementById('batch-clear-button');

    // --- State ---
    let allFiles = [];  // Master file list from server
    let currentSortKey = null;
    let currentSortAsc = true;
    let favorites = JSON.parse(localStorage.getItem('favorites') || '[]');
    let deferredPrompt;
    const LARGE_FILE_THRESHOLD = 100 * 1024 * 1024; // 100MB
    let currentPath = ''; // Current directory path
    let currentViewMode = localStorage.getItem('viewMode') || 'list';

    // --- PWA Service Worker ---
    if ('serviceWorker' in navigator) {
        window.addEventListener('load', () => {
            navigator.serviceWorker.register('/assets/sw.js')
                .then(reg => console.log('Service Worker registered:', reg))
                .catch(err => console.log('Service Worker registration failed:', err));
        });
    }

    window.addEventListener('beforeinstallprompt', (e) => {
        // Prevent Chrome 67 and earlier from automatically showing the prompt
        e.preventDefault();
        // Stash the event so it can be triggered later.
        deferredPrompt = e;

        // Show an install button in the UI (if we want to add one)
        const installBtn = document.getElementById('pwa-install-btn');
        if (installBtn) installBtn.style.display = 'block';

        console.log('PWA Install prompt available');
    });

    // Handle install button click
    const installBtn = document.getElementById('pwa-install-btn');
    if (installBtn) {
        installBtn.addEventListener('click', async () => {
            if (deferredPrompt) {
                deferredPrompt.prompt();
                const { outcome } = await deferredPrompt.userChoice;
                console.log(`User response to install prompt: ${outcome}`);
                deferredPrompt = null;
                installBtn.style.display = 'none';
            }
        });
    }

    window.addEventListener('appinstalled', () => {
        console.log('PWA installed successfully');
        if (installBtn) installBtn.style.display = 'none';
    });

    // --- Theme Toggle ---
    function applyTheme(theme) {
        if (theme === 'dark') {
            document.body.classList.add('dark-mode');
            themeIcon.textContent = '☀️'; // Sun icon for dark mode (to switch to light)
        } else {
            document.body.classList.remove('dark-mode');
            themeIcon.textContent = '🌙'; // Moon icon for light mode (to switch to dark)
        }
    }

    // Load theme preference from localStorage
    const savedTheme = localStorage.getItem('theme');
    if (savedTheme) {
        applyTheme(savedTheme);
    } else {
        // Detect system preference for dark or light mode
        const prefersDark = window.matchMedia && window.matchMedia('(prefers-color-scheme: dark)').matches;
        applyTheme(prefersDark ? 'dark' : 'light');
    }

    // Toggle theme on button click
    themeToggleButton.addEventListener('click', () => {
        const currentTheme = document.body.classList.contains('dark-mode') ? 'dark' : 'light';
        const newTheme = currentTheme === 'dark' ? 'light' : 'dark';
        applyTheme(newTheme);
        localStorage.setItem('theme', newTheme);
    });

    // --- View Mode Toggle ---
    function applyViewMode(mode) {
        if (tableContainer) {
            if (mode === 'grid') {
                tableContainer.classList.add('grid-view');
            } else {
                tableContainer.classList.remove('grid-view');
            }
        }
    }

    applyViewMode(currentViewMode);

    if (viewToggleButton) {
        viewToggleButton.addEventListener('click', () => {
            currentViewMode = currentViewMode === 'grid' ? 'list' : 'grid';
            localStorage.setItem('viewMode', currentViewMode);
            applyViewMode(currentViewMode);
        });
    }

    // --- Custom Confirmation Modal Logic ---
    let currentConfirmCallback = null;

    /**
     * Shows a custom confirmation modal.
     * @param {string} message The message to display in the modal.
     * @param {function} onConfirm Callback function to execute if the user confirms.
     */
    function showConfirmModal(message, onConfirm) {
        confirmationModalMessage.textContent = message;
        currentConfirmCallback = onConfirm; // Store the callback
        doNotAskAgainCheckbox.checked = false; // Reset checkbox state every time modal is opened

        confirmationModalOverlay.classList.add('active'); // Show modal

        // Ensure previous listeners are removed to prevent multiple calls
        modalConfirmButton.onclick = null;
        modalCancelButton.onclick = null;

        modalConfirmButton.onclick = () => {
            if (doNotAskAgainCheckbox.checked) {
                localStorage.setItem('doNotAskAgainDelete', 'true'); // Set preference
            }
            if (currentConfirmCallback) {
                currentConfirmCallback(true);
            }
            hideConfirmModal();
        };

        modalCancelButton.onclick = () => {
            if (currentConfirmCallback) {
                currentConfirmCallback(false); // Indicate cancellation
            }
            hideConfirmModal();
        };

        // Allow clicking outside to close
        confirmationModalOverlay.addEventListener('click', (event) => {
            if (event.target === confirmationModalOverlay) {
                if (currentConfirmCallback) {
                    currentConfirmCallback(false); // Indicate cancellation
                }
                hideConfirmModal();
            }
        }, { once: true }); // Use once to prevent multiple bindings
    }

    function hideConfirmModal() {
        confirmationModalOverlay.classList.remove('active');
        currentConfirmCallback = null; // Clear the callback
    }


    // --- File Listing ---
    async function fetchFiles() {
        try {
            const response = await fetch(`/api/files?path=${encodeURIComponent(currentPath)}`);
            if (!response.ok) {
                const errorText = await response.text();
                console.error('Error fetching files:', response.status, errorText);
                filesTableBody.innerHTML = `<tr><td colspan="6" style="color: var(--error-color);">Error loading files: ${errorText}</td></tr>`;
                noFilesMessage.style.display = 'none';
                downloadAllZipButton.style.display = 'none';
                return;
            }
            const data = await response.json();
            allFiles = data.files || [];
            updateBreadcrumbs();
            applySearchAndSort();
        } catch (error) {
            noFilesMessage.style.display = 'none';
            downloadAllZipButton.style.display = 'none';
        }

        // Fetch storage info whenever we refresh files
        fetchStorageInfo();
    }

    async function fetchStorageInfo() {
        try {
            const response = await fetch('/api/storage');
            if (response.ok) {
                const data = await response.json();
                document.getElementById('storage-free').textContent = formatBytes(data.availableBytes);
                document.getElementById('storage-total').textContent = formatBytes(data.totalBytes);
                document.getElementById('storage-progress-bar').style.width = `${data.usagePercentage}%`;
            }
        } catch (error) {
            console.error('Failed to fetch storage info:', error);
        }
    }

    function applySearchAndSort() {
        let filtered = allFiles;
        const query = searchInput.value.trim().toLowerCase();
        if (query) {
            filtered = filtered.filter(f => f.name.toLowerCase().includes(query));
        }
        if (currentSortKey) {
            filtered = [...filtered].sort((a, b) => {
                let valA = a[currentSortKey];
                let valB = b[currentSortKey];
                if (currentSortKey === 'size') {
                    valA = Number(valA) || 0;
                    valB = Number(valB) || 0;
                } else {
                    valA = String(valA).toLowerCase();
                    valB = String(valB).toLowerCase();
                }
                if (valA < valB) return currentSortAsc ? -1 : 1;
                if (valA > valB) return currentSortAsc ? 1 : -1;
                return 0;
            });
        }
        // Pin favorites to top
        const fav = filtered.filter(f => favorites.includes(f.name) && !f.isDirectory);

        // Directories first, then rest
        const dirs = filtered.filter(f => f.isDirectory && !fav.includes(f));
        const rest = filtered.filter(f => !f.isDirectory && !fav.includes(f));

        renderFiles([...dirs, ...fav, ...rest]);
    }

    // --- Directory Navigation ---
    window.navigateIntoFolder = function (folderName) {
        if (currentPath.length > 0) {
            currentPath += `/${folderName}`;
        } else {
            currentPath = folderName;
        }
        fetchFiles();
    };

    function updateBreadcrumbs() {
        if (!breadcrumbsContainer) return;

        // Clear dynamic items
        breadcrumbsContainer.innerHTML = '<span class="breadcrumb-item" data-path="" style="cursor: pointer; color: var(--primary-color);">Home</span>';

        if (currentPath) {
            const parts = currentPath.split('/');
            let buildPath = '';

            parts.forEach((part, index) => {
                const separator = document.createElement('span');
                separator.textContent = ' > ';
                separator.style.color = 'var(--text-secondary)';
                breadcrumbsContainer.appendChild(separator);

                buildPath += (index > 0 ? '/' : '') + part;

                const partSpan = document.createElement('span');
                partSpan.className = 'breadcrumb-item';
                partSpan.textContent = part;
                partSpan.dataset.path = buildPath;

                if (index < parts.length - 1) {
                    partSpan.style.cursor = 'pointer';
                    partSpan.style.color = 'var(--primary-color)';
                } else {
                    partSpan.style.color = 'var(--text-primary)';
                    partSpan.style.fontWeight = 'bold';
                }

                breadcrumbsContainer.appendChild(partSpan);
            });
        }

        // Add click listeners
        breadcrumbsContainer.querySelectorAll('.breadcrumb-item[data-path]').forEach(item => {
            item.addEventListener('click', (e) => {
                const targetPath = e.target.dataset.path;
                if (targetPath !== currentPath) {
                    currentPath = targetPath;
                    fetchFiles();
                }
            });
        });
    }

    // --- Search ---
    searchInput.addEventListener('input', () => applySearchAndSort());

    // --- Sort ---
    document.querySelectorAll('#files-table thead th.sortable').forEach(th => {
        th.addEventListener('click', () => {
            const key = th.dataset.sort;
            if (currentSortKey === key) {
                currentSortAsc = !currentSortAsc;
            } else {
                currentSortKey = key;
                currentSortAsc = true;
            }
            document.querySelectorAll('.sort-arrow').forEach(a => a.textContent = '');
            th.querySelector('.sort-arrow').textContent = currentSortAsc ? ' ▲' : ' ▼';
            applySearchAndSort();
        });
    });

    function renderFiles(files) {
        filesTableBody.innerHTML = '';
        selectAllCheckbox.checked = false;
        selectAllCheckbox.indeterminate = false;
        updateDownloadButtonLabel();

        if (!files || files.length === 0) {
            noFilesMessage.style.display = 'block';
            downloadAllZipButton.style.display = 'none'; // Hide button if no files
            return;
        }
        noFilesMessage.style.display = 'none';
        downloadAllZipButton.style.display = 'block';

        files.forEach(file => {
            const row = filesTableBody.insertRow();
            // Dynamically add data attributes for easy access
            row.dataset.fileName = file.name;

            // Checkbox:select
            const checkCell = row.insertCell();
            checkCell.dataset.label = 'Select';
            const checkbox = document.createElement('input');
            checkbox.type = 'checkbox';
            checkbox.className = 'file-select';
            checkbox.dataset.fileName = file.name;
            checkCell.appendChild(checkbox);

            // Row selection logic
            row.onclick = (e) => {
                if (e.target.tagName !== 'INPUT' && e.target.tagName !== 'BUTTON' && e.target.tagName !== 'A' && e.target.tagName !== 'svg' && e.target.tagName !== 'path') {
                    checkbox.checked = !checkbox.checked;
                    updateBatchBar();
                }
            };

            checkbox.onchange = () => updateBatchBar();

            // Add data-label attributes for responsive CSS
            const nameCell = row.insertCell();
            nameCell.dataset.label = 'Name';

            const nameWrapper = document.createElement('div');
            nameWrapper.style.display = 'flex';
            nameWrapper.style.alignItems = 'center';

            // Thumbnail / Icon logic
            const isImage = file.type && file.type.startsWith('image/');
            if (file.isDirectory) {
                const icon = document.createElement('span');
                icon.className = 'file-icon-placeholder';
                icon.textContent = '📁';
                nameWrapper.appendChild(icon);
            } else if (isImage) {
                const thumb = document.createElement('img');
                thumb.src = file.downloadUrl + `?path=${encodeURIComponent(currentPath)}`;
                thumb.className = 'file-thumbnail';
                nameWrapper.appendChild(thumb);
            } else {
                const icon = document.createElement('span');
                icon.className = 'file-icon-placeholder';
                icon.textContent = getFileEmoji(file.type);
                nameWrapper.appendChild(icon);
            }

            const fileNameText = document.createElement('span');
            fileNameText.textContent = file.name;
            nameWrapper.appendChild(fileNameText);

            if (file.size > LARGE_FILE_THRESHOLD) {
                const tag = document.createElement('span');
                tag.className = 'large-file-tag';
                tag.textContent = 'Large';
                tag.title = 'Greater than 100MB';
                nameWrapper.appendChild(tag);
            }
            nameCell.appendChild(nameWrapper);

            const sizeCell = row.insertCell();
            sizeCell.textContent = file.formattedSize || formatBytes(file.size);
            sizeCell.dataset.label = 'Size';

            const modifiedCell = row.insertCell();
            modifiedCell.textContent = file.lastModified;
            modifiedCell.dataset.label = 'Last Modified';

            const typeCell = row.insertCell();
            typeCell.textContent = file.type;
            typeCell.dataset.label = 'Type';

            // Custom Media Gallery Intercept
            const isVideo = file.type && file.type.startsWith('video/');
            const isPdf = file.type === 'application/pdf';
            const isText = file.type && (file.type.startsWith('text/') || file.type === 'application/json' || file.type === 'application/xml' || file.type === 'application/javascript');
            const isPreviewable = isImage || isVideo || isPdf || isText;

            if (file.isDirectory) {
                nameCell.style.cursor = 'pointer';
                nameCell.style.color = 'var(--primary-color)';
                nameCell.title = 'Open folder';
                nameCell.style.fontWeight = 'bold';
                nameCell.onclick = (e) => {
                    e.stopPropagation();
                    navigateIntoFolder(file.name);
                };
            } else if (isPreviewable) {
                nameCell.style.cursor = 'pointer';
                nameCell.style.color = 'var(--primary-color)';
                nameCell.title = 'Click to preview';
                nameCell.onclick = () => openMediaGallery(file);
            }

            // Add the action icons container to the last cell
            const actionsCell = row.insertCell();
            actionsCell.dataset.label = 'Actions';
            actionsCell.style.textAlign = 'right'; // Align icons to the right

            const actionIconsContainer = document.createElement('div');
            actionIconsContainer.className = 'action-icons-container';

            if (!file.isDirectory) {
                // Download Button
                const downloadButton = document.createElement('button');
                downloadButton.className = 'icon-button download-icon';
                downloadButton.title = `Download ${file.name}`;
                downloadButton.innerHTML = `
                        <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">
                            <path d="M12 16L7 11H11V4H13V11H17L12 16ZM20 18H4V20H20V18Z"/>
                        </svg>
                    `;
                downloadButton.onclick = (event) => {
                    event.stopPropagation();
                    window.location.href = file.downloadUrl + `?path=${encodeURIComponent(currentPath)}`;
                };
                actionIconsContainer.appendChild(downloadButton);
            }

            // Rename Icon
            const renameButton = document.createElement('button');
            renameButton.className = 'icon-button rename-icon';
            renameButton.title = `Rename ${file.name}`;
            renameButton.innerHTML = `
                    <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">
                        <path d="M3 17.25V21h3.75L17.81 9.94l-3.75-3.75L3 17.25zM20.71 7.04c.39-.39.39-1.02 0-1.41l-2.34-2.34c-.39-.39-1.02-.39-1.41 0l-1.83 1.83 3.75 3.75 1.83-1.83z"/>
                    </svg>
                `;
            renameButton.onclick = (event) => {
                event.stopPropagation();
                showRenameModal(file.name);
            };
            actionIconsContainer.appendChild(renameButton);

            // Favorite Icon
            const favButton = document.createElement('button');
            favButton.className = 'icon-button fav-icon' + (favorites.includes(file.name) ? ' active' : '');
            favButton.title = favorites.includes(file.name) ? 'Unpin' : 'Pin to top';
            favButton.innerHTML = favorites.includes(file.name) ? '⭐' : '☆';
            favButton.onclick = (event) => {
                event.stopPropagation();
                toggleFavorite(file.name);
            };
            actionIconsContainer.appendChild(favButton);

            // Delete Icon
            const deleteButton = document.createElement('button');
            deleteButton.className = 'icon-button delete-icon';
            deleteButton.title = `Delete ${file.name}`;
            deleteButton.innerHTML = `
                    <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 24 24">
                        <path d="M6 19c0 1.1.9 2 2 2h8c1.1 0 2-.9 2-2V7H6v12ZM19 4h-3.5l-1-1h-5l-1 1H5V6h14V4Z"/>
                    </svg>
                `;
            deleteButton.onclick = (event) => {
                event.stopPropagation(); // Prevent row click from interfering if any
                confirmDeleteFile(file.name);
            };
            actionIconsContainer.appendChild(deleteButton);

            actionsCell.appendChild(actionIconsContainer);
        });
    }

    function confirmDeleteFile(fileName) {
        // Check localStorage preference first
        const doNotAskAgain = localStorage.getItem('doNotAskAgainDelete') === 'true';

        if (doNotAskAgain) {
            deleteFile(fileName); // Proceed directly if preference is set
        } else {
            showConfirmModal(`Delete "${fileName}"?`, (confirmed) => { // Shorter message
                if (confirmed) {
                    deleteFile(fileName);
                }
            });
        }
    }
    function showError(err) {
        const errorMsg = document.createElement('p');
        errorMsg.textContent = err;
        errorMsg.style.color = 'var(--error-color)';
        errorMsg.style.marginTop = '10px';
        errorMsg.style.textAlign = 'center';
        uploadProgressContainer.appendChild(errorMsg); // Temporary display area
        setTimeout(() => errorMsg.remove(), 5000); // Remove after 5 seconds

    }

    async function deleteFile(fileName) {
        try {
            const response = await fetch('/api/delete', {
                method: 'POST',
                headers: {
                    'Content-Type': 'application/json',
                },
                body: JSON.stringify({ filename: fileName, path: currentPath })
            });
            const result = await response.json();
            if (response.ok) {
                // Update the specific row
                const deletedRow = filesTableBody.querySelector(`[data-file-name="${fileName}"]`);
                if (deletedRow) {
                    deletedRow.remove();
                }
                if (filesTableBody.children.length === 0) {
                    noFilesMessage.style.display = 'block';
                    downloadAllZipButton.style.display = 'none';
                }
                updateDownloadButtonLabel()
                // Optionally show a temporary success message
                console.log(`Successfully deleted: ${fileName}`);
            } else {
                // Using a custom message display instead of alert
                console.error(`Error deleting file: ${result.error || 'Unknown error'}`);

                showError(
                    `Failed to delete ${fileName}: ${result.error || 'Unknown error'}`
                )

            }
        } catch (error) {
            console.error('Failed to send delete request:', error);
            showError(
                `Failed to send delete request for "${fileName}". Please check network.`
            )
        }
    }

    // --- Rename Logic ---
    let currentRenameFile = null;

    function showRenameModal(oldName) {
        currentRenameFile = oldName;
        renameInput.value = oldName;
        renameModalOverlay.classList.add('active');
        renameInput.focus();

        modalRenameConfirmButton.onclick = () => {
            const newName = renameInput.value.trim();
            if (newName && newName !== oldName) {
                renameFileReq(oldName, newName);
            }
            hideRenameModal();
        };

        modalRenameCancelButton.onclick = () => {
            hideRenameModal();
        };

        renameModalOverlay.addEventListener('click', (event) => {
            if (event.target === renameModalOverlay) {
                hideRenameModal();
            }
        }, { once: true });
    }

    function hideRenameModal() {
        renameModalOverlay.classList.remove('active');
        currentRenameFile = null;
    }

    async function renameFileReq(oldName, newName) {
        try {
            const response = await fetch('/api/rename', {
                method: 'POST',
                headers: { 'Content-Type': 'application/json' },
                body: JSON.stringify({ oldName, newName, path: currentPath })
            });
            const result = await response.json();
            if (response.ok) {
                console.log(`Successfully renamed ${oldName} to ${newName}`);
                fetchFiles();
            } else {
                console.error(`Error renaming file: ${result.error || 'Unknown error'}`);
                showError(`Failed to rename ${oldName}: ${result.error || 'Unknown error'}`);
            }
        } catch (error) {
            console.error('Failed to send rename request:', error);
            showError(`Failed to send rename request for "${oldName}". Please check network.`);
        }
    }


    // --- Drag and Drop & File Upload ---
    if (selectFilesBtn) {
        selectFilesBtn.addEventListener('click', () => fileInput.click());
    }
    if (selectFolderBtn) {
        selectFolderBtn.addEventListener('click', () => folderInput.click());
    }
    dropZone.addEventListener('click', (event) => {
        if (event.target === dropZone || event.target.tagName === 'P') {
            event.stopPropagation();
            fileInput.click()
        }
    });

    dropZone.addEventListener('dragover', (event) => {
        event.preventDefault();
        dropZone.classList.add('dragover');
    });

    dropZone.addEventListener('dragleave', () => {
        dropZone.classList.remove('dragover');
    });

    dropZone.addEventListener('drop', (event) => {
        event.preventDefault();
        dropZone.classList.remove('dragover');

        const items = event.dataTransfer.items;
        if (items && items.length > 0) {
            handleItems(items);
        } else if (event.dataTransfer.files.length > 0) {
            handleFiles(event.dataTransfer.files);
        }
    });

    function handleItems(items) {
        for (let i = 0; i < items.length; i++) {
            const item = items[i];
            if (item.kind === 'file') {
                const entry = item.webkitGetAsEntry();
                if (entry) {
                    processEntry(entry, "");
                }
            }
        }
    }

    function processEntry(entry, currentPath) {
        if (entry.isFile) {
            entry.file(file => {
                uploadFile(file, currentPath + file.name);
            });
        } else if (entry.isDirectory) {
            const dirReader = entry.createReader();
            const newPath = currentPath + entry.name + '/';

            // readEntries might not read all in one go if there are many files, 
            // but for simple folders it usually does. A robust implementation would call it recursively until empty,
            // but simple is fine for this context.
            const readAllEntries = () => {
                dirReader.readEntries(entries => {
                    if (entries.length > 0) {
                        entries.forEach(e => processEntry(e, newPath));
                        readAllEntries();
                    }
                });
            };
            readAllEntries();
        }
    }

    fileInput.addEventListener('change', (event) => {
        const files = event.target.files;
        if (files.length > 0) {
            handleFiles(files);
        }
        // Clear the file input so the same file can be selected again
        event.target.value = '';
    });

    folderInput.addEventListener('change', (event) => {
        const files = event.target.files;
        if (files.length > 0) {
            handleFiles(files);
        }
        event.target.value = '';
    });

    function handleFiles(files) {
        Array.from(files).forEach(file => {
            // Append currentPath to any webkitRelativePath uploads so it goes into the current folder
            const fullPath = file.webkitRelativePath ? `${currentPath.length > 0 ? currentPath + '/' : ''}${file.webkitRelativePath}` : file.name;
            uploadFile(file, fullPath);
        });
    }

    async function uploadFile(file, relativePath = "") {
        const CHUNK_SIZE = 5 * 1024 * 1024; // 5MB chunks
        const totalChunks = Math.ceil(file.size / CHUNK_SIZE);
        const displayPath = relativePath || file.name;

        // Create progress display for this file
        const progressItem = document.createElement('div');
        progressItem.className = 'progress-bar-item';
        const fileNameSpan = document.createElement('span');
        fileNameSpan.textContent = `${displayPath} (${formatBytes(file.size)}): `;
        const progressBar = document.createElement('div');
        progressBar.className = 'progress-bar';
        const progressBarFill = document.createElement('div');
        progressBarFill.className = 'progress-bar-fill';
        const progressStatus = document.createElement('span');
        progressStatus.className = 'progress-bar-status';

        progressBar.appendChild(progressBarFill);
        progressItem.appendChild(fileNameSpan);
        progressItem.appendChild(progressBar);
        progressItem.appendChild(progressStatus);
        uploadProgressContainer.prepend(progressItem);

        if (file.size === 0) {
            progressBarFill.style.backgroundColor = 'var(--error-color)';
            progressStatus.textContent = 'Error: Cannot upload empty file';
            return;
        }

        let totalUploadedBytes = 0;

        for (let chunkIndex = 0; chunkIndex < totalChunks; chunkIndex++) {
            const start = chunkIndex * CHUNK_SIZE;
            const end = Math.min(start + CHUNK_SIZE, file.size);
            const chunk = file.slice(start, end);

            const formData = new FormData();
            formData.append('file', chunk, file.name);

            try {
                const responseText = await new Promise((resolve, reject) => {
                    const xhr = new XMLHttpRequest();
                    xhr.open('POST', '/api/upload/chunk', true);

                    // Headers required for chunk reassembly
                    xhr.setRequestHeader('X-File-Name', encodeURIComponent(file.name));
                    xhr.setRequestHeader('X-Chunk-Index', chunkIndex);
                    xhr.setRequestHeader('X-Total-Chunks', totalChunks);
                    xhr.setRequestHeader('X-Total-Size', file.size);
                    if (relativePath) {
                        xhr.setRequestHeader('X-Relative-Path', encodeURIComponent(relativePath));
                    }

                    // Intra-chunk progress
                    xhr.upload.addEventListener('progress', (event) => {
                        if (event.lengthComputable) {
                            const chunkLoaded = event.loaded;
                            const currentTotalUploaded = totalUploadedBytes + chunkLoaded;
                            const percentComplete = (currentTotalUploaded / file.size) * 100;
                            progressBarFill.style.width = percentComplete.toFixed(2) + '%';
                            progressStatus.textContent = `${percentComplete.toFixed(0)}%`;
                        }
                    });

                    xhr.addEventListener('load', () => {
                        if (xhr.status >= 200 && xhr.status < 300) {
                            resolve(xhr.responseText);
                        } else {
                            reject(new Error(`Error: ${xhr.status} - ${xhr.responseText || 'Upload failed'}`));
                        }
                    });

                    xhr.addEventListener('error', () => {
                        reject(new Error('Network Error'));
                    });

                    xhr.send(formData);
                });

                totalUploadedBytes += chunk.size;

            } catch (error) {
                progressBarFill.style.backgroundColor = 'var(--error-color)';
                progressStatus.textContent = error.message;
                console.error(`Upload failed for chunk ${chunkIndex} of ${file.name}:`, error);
                return; // Stop uploading further chunks
            }
        }

        // All chunks uploaded successfully
        progressBarFill.style.width = '100%';
        progressBarFill.style.backgroundColor = 'var(--success-color)';
        progressStatus.textContent = `Success`;
        setTimeout(() => progressItem.remove(), 3000);
        fetchFiles();
    }

    /**
     * Formats bytes into a human-readable string (e.g., 1.23 MB).
     * @param {number} bytes The number of bytes.
     * @param {number} decimals The number of decimal places for the output.
     * @returns {string} Formatted size string.
     * This is, of course, GPT. If you said you have more than 1TB, I won't believe you, and YB is a trillion TB. :)
     */
    function formatBytes(bytes, decimals = 2) {
        if (bytes === 0) return '0 Bytes';
        const k = 1024;
        const dm = decimals < 0 ? 0 : decimals;
        const sizes = ['Bytes', 'KB', 'MB', 'GB', 'TB', 'PB', 'EB', 'ZB', 'YB'];
        const i = Math.floor(Math.log(bytes) / Math.log(k));
        return parseFloat((bytes / Math.pow(k, i)).toFixed(dm)) + ' ' + sizes[i];
    }

    function getFileEmoji(type) {
        if (!type) return '📄';
        if (type.startsWith('image/')) return '🖼️';
        if (type.startsWith('video/')) return '🎥';
        if (type.startsWith('audio/')) return '🎵';
        if (type === 'application/pdf') return '📕';
        if (type.includes('zip') || type.includes('compressed')) return '📦';
        if (type.startsWith('text/') || type.includes('javascript') || type.includes('json')) return '📄';
        return '📄';
    }

    pasteButton.addEventListener('click', async () => {
        try {
            const text = await navigator.clipboard.readText();
            if (text.length > 0) {
                // Determine the next available filename
                let pasteIndex = 1;
                let fileName = `paste_${pasteIndex}.txt`;
                const existingFiles = Array.from(filesTableBody.querySelectorAll('[data-file-name]'))
                    .map(row => row.dataset.fileName);

                while (existingFiles.includes(fileName)) {
                    pasteIndex++;
                    fileName = `paste_${pasteIndex}.txt`;
                }

                const blob = new Blob([text], { type: 'text/plain' });
                const file = new File([blob], fileName, { type: 'text/plain', lastModified: new Date().getTime() });
                uploadFile(file, fileName); // Use the uploadFile function
            } else {
                showError('Clipboard is empty or contains no text.', 'info');
            }
        } catch (err) {
            console.error('Failed to read clipboard contents: ', err);
            showError('Failed to read clipboard. Please grant clipboard permissions.', 'error');
        }
    });
    function updateDownloadButtonLabel() {
        const all = filesTableBody.querySelectorAll('.file-select');
        const checkedCount = filesTableBody.querySelectorAll('.file-select:checked').length;

        downloadAllZipButton.textContent = (checkedCount === 0 || checkedCount === all.length)
            ? 'Download All as Zip'
            : `Download Selected (${checkedCount})`;

    }

    // select files
    selectAllCheckbox.addEventListener('change', () => {
        const all = filesTableBody.querySelectorAll('.file-select');
        all.forEach(cb => cb.checked = selectAllCheckbox.checked);
        updateBatchBar();
    });

    function updateBatchBar() {
        const all = filesTableBody.querySelectorAll('.file-select');
        const checked = filesTableBody.querySelectorAll('.file-select:checked');
        const count = checked.length;

        // Update select all state
        selectAllCheckbox.checked = (all.length > 0 && all.length === count);
        selectAllCheckbox.indeterminate = count > 0 && count < all.length;

        // Update row highlights
        all.forEach(cb => {
            const row = cb.closest('tr');
            if (cb.checked) row.classList.add('selected');
            else row.classList.remove('selected');
        });

        // Update floating bar
        if (count > 0) {
            batchCount.textContent = count;
            batchActionBar.classList.add('active');
        } else {
            batchActionBar.classList.remove('active');
        }

        updateDownloadButtonLabel();
    }

    batchClearButton.addEventListener('click', () => {
        const all = filesTableBody.querySelectorAll('.file-select');
        all.forEach(cb => cb.checked = false);
        updateBatchBar();
    });

    batchDownloadButton.addEventListener('click', () => {
        const checked = filesTableBody.querySelectorAll('.file-select:checked');
        const files = [...checked].map(cb => cb.dataset.fileName);
        downloadZip(files);
    });

    batchDeleteButton.addEventListener('click', () => {
        const checked = filesTableBody.querySelectorAll('.file-select:checked');
        const files = [...checked].map(cb => cb.dataset.fileName);
        if (files.length === 0) return;

        showConfirmModal(`Delete ${files.length} selected items?`, (confirmed) => {
            if (confirmed) {
                // Sequential delete for simplicity, or we could add a batch endpoint
                Promise.all(files.map(f => deleteFile(f))).then(() => {
                    updateBatchBar();
                });
            }
        });
    });
    /* Handled by updateBatchBar now */
    const downloadZip = (files) => {
        //this is a workaround to make the user download when the request start
        const form = document.createElement('form');
        form.method = 'POST';
        form.action = '/api/zip';
        form.style.display = 'none';

        files.forEach(file => {
            const input = document.createElement('input');
            input.type = 'hidden';
            input.name = 'f';
            input.value = file;
            form.appendChild(input);
        });

        document.body.appendChild(form);
        form.submit();
        document.body.removeChild(form);
    };

    downloadAllZipButton.addEventListener("click", () => {
        const selectedCheckboxes = filesTableBody.querySelectorAll(
            ".file-select:checked",
        );
        const files = [...selectedCheckboxes].map(cb => cb.dataset.fileName)
        downloadZip(files)

    });

    // --- Media Gallery Logic ---
    let currentMediaUrl = null;

    function openMediaGallery(file) {
        mediaGalleryContent.innerHTML = '';
        currentMediaUrl = file.downloadUrl;

        if (file.type && file.type.startsWith('image/')) {
            const img = document.createElement('img');
            img.src = file.downloadUrl;
            mediaGalleryContent.appendChild(img);
        } else if (file.type && file.type.startsWith('video/')) {
            const video = document.createElement('video');
            video.src = file.downloadUrl;
            video.controls = true;
            video.autoplay = true;
            mediaGalleryContent.appendChild(video);
        } else if (file.type === 'application/pdf') {
            const iframe = document.createElement('iframe');
            iframe.src = file.downloadUrl;
            iframe.style.width = '80vw';
            iframe.style.height = '80vh';
            iframe.style.border = 'none';
            iframe.style.borderRadius = '12px';
            mediaGalleryContent.appendChild(iframe);
        } else {
            // Text/code preview
            const pre = document.createElement('pre');
            pre.style.maxWidth = '80vw';
            pre.style.maxHeight = '75vh';
            pre.style.overflow = 'auto';
            pre.style.padding = '20px';
            pre.style.borderRadius = '12px';
            pre.style.background = 'var(--glass-bg)';
            pre.style.color = 'var(--text-primary)';
            pre.style.fontSize = '0.9rem';
            pre.style.whiteSpace = 'pre-wrap';
            pre.style.wordBreak = 'break-word';
            pre.textContent = 'Loading...';
            mediaGalleryContent.appendChild(pre);
            fetch(file.downloadUrl).then(r => r.text()).then(text => {
                pre.textContent = text;
            }).catch(() => {
                pre.textContent = 'Failed to load file content.';
            });
        }

        galleryDownloadButton.onclick = () => {
            const a = document.createElement('a');
            a.href = file.downloadUrl;
            a.download = file.name;
            document.body.appendChild(a);
            a.click();
            document.body.removeChild(a);
        };

        mediaGalleryOverlay.classList.add('active');
    }

    galleryCloseButton.onclick = closeMediaGallery;

    mediaGalleryOverlay.addEventListener('click', (event) => {
        if (event.target === mediaGalleryOverlay || event.target === mediaGalleryContent) {
            closeMediaGallery();
        }
    });

    function closeMediaGallery() {
        mediaGalleryOverlay.classList.remove('active');
        mediaGalleryContent.innerHTML = '';
        currentMediaUrl = null;
    }

    // --- Favorites ---
    function toggleFavorite(fileName) {
        if (favorites.includes(fileName)) {
            favorites = favorites.filter(f => f !== fileName);
        } else {
            favorites.push(fileName);
        }
        localStorage.setItem('favorites', JSON.stringify(favorites));
        applySearchAndSort();
    }

    // --- Connected Devices Polling ---
    async function pollConnectedClients() {
        try {
            const resp = await fetch('/api/clients');
            if (resp.ok) {
                const data = await resp.json();
                connectedCount.textContent = data.count || 0;
                connectedBadge.style.display = 'block';
                connectedBadge.title = (data.clients || []).join(', ');
                if ((data.count || 0) > 0) {
                    connectedBadge.classList.add('pulse');
                } else {
                    connectedBadge.classList.remove('pulse');
                }
            }
        } catch (e) { /* ignore poll errors */ }
    }
    pollConnectedClients();
    setInterval(pollConnectedClients, 10000);

    // --- Activity Log ---
    async function fetchActivityLog() {
        try {
            const resp = await fetch('/api/logs');
            if (resp.ok) {
                const data = await resp.json();
                renderActivityLog(data.logs || []);
            }
        } catch (e) { /* ignore */ }
    }

    function renderActivityLog(logs) {
        if (!logs.length) {
            activityLogContainer.innerHTML = '<p style="color:var(--text-secondary);text-align:center;">No activity yet.</p>';
            return;
        }
        activityLogContainer.innerHTML = logs.slice(0, 50).map(log => {
            const date = new Date(log.timestamp);
            const time = date.toLocaleString();
            const icon = log.action === 'upload' ? '⬆️' : log.action === 'download' ? '⬇️' : log.action === 'delete' ? '🗑️' : '✏️';
            return `<div class="log-entry">
                <span class="log-icon">${icon}</span>
                <span class="log-details">
                    <strong>${log.action}</strong> ${log.fileName}
                    <br><small>${time} &middot; ${log.clientIp}</small>
                </span>
            </div>`;
        }).join('');
    }

    fetchActivityLog();
    setInterval(fetchActivityLog, 15000);

    // Initial load of files when the page is ready
    fetchFiles();
});